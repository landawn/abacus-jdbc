package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.FileReader;
import java.io.FilterInputStream;
import java.io.FilterReader;
import java.io.PushbackInputStream;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;

class JdbcRowMappingTest extends JdbcTestSupport {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void biRowMapper_resolvesNestedPathsSuppliedByColumnMetadata(final boolean withPrefixes) throws SQLException {
        final List<String> labels = List.of("DISPLAY", "obsolete");
        final Map<String, String> prefixes = withPrefixes ? Map.of("u", "user") : Map.of();
        when(mockResultSet.getString(1)).thenReturn("Ada");

        try (var metadata = Mockito.mockStatic(QueryUtil.class, Mockito.CALLS_REAL_METHODS)) {
            metadata.when(() -> QueryUtil.columnToPropNameMap(NestedEntity.class))
                    .thenReturn(ImmutableMap.of("display", "user.name", "obsolete", "user.missing"));

            final Jdbc.BiRowMapper<NestedEntity> mapper = Jdbc.BiRowMapper.to(NestedEntity.class, prefixes, true);
            assertEquals("Ada", mapper.apply(mockResultSet, labels).getUser().getName());
            verify(mockResultSet, never()).getObject(2);
            final Jdbc.BiRowMapper<NestedEntity> strict = Jdbc.BiRowMapper.to(NestedEntity.class, prefixes, false);
            assertThrows(IllegalArgumentException.class, () -> strict.apply(mockResultSet, labels));

            // RowExtractor.forType also falls back to columnToPropNameMap -> JdbcUtil.getSubPropInfo (L1467-1468)
            final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(NestedEntity.class, List.of("display"));
            final Object[] row = new Object[1];
            extractor.accept(mockResultSet, row);
            assertEquals("Ada", row[0]);
        }
    }

    @Table(alias = "dup")
    public static class DuplicateAliasChild {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    public static class DeepItem {
        private String title;

        public String getTitle() {
            return title;
        }

        public void setTitle(final String title) {
            this.title = title;
        }
    }

    public static class DeepDept {
        private List<DeepItem> items;

        public List<DeepItem> getItems() {
            return items;
        }

        public void setItems(final List<DeepItem> items) {
            this.items = items;
        }
    }

    public static class NestedPathResolutionEntity {
        private int id;
        private String tag;
        private DuplicateAliasChild firstDup;
        private DuplicateAliasChild secondDup;
        private DeepDept dept;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }

        public DuplicateAliasChild getFirstDup() {
            return firstDup;
        }

        public void setFirstDup(final DuplicateAliasChild firstDup) {
            this.firstDup = firstDup;
        }

        public DuplicateAliasChild getSecondDup() {
            return secondDup;
        }

        public void setSecondDup(final DuplicateAliasChild secondDup) {
            this.secondDup = secondDup;
        }

        public DeepDept getDept() {
            return dept;
        }

        public void setDept(final DeepDept dept) {
            this.dept = dept;
        }
    }

    @Test
    void rowExtractorForTypeHandlesAmbiguousAliasesMalformedDotsPrefixesAndNestedPlurals() throws SQLException {
        // Exercises L1396-1397 (duplicate @Table alias), L1419 (dot <= 0 & dot >= len-1),
        // L1427 (configuredPrefixes miss & empty), L1437 (start > 0 with null & non-matching siblings),
        // L1449 (!childType.isBean())
        final List<String> labels = Arrays.asList(null, "id", ".leading", "dept.", "dup.id", "emptyP.id", "miss.id", "tag.sub", "dept.item.title");
        final Map<String, String> prefixes = Map.of("emptyP", "", "alias", "dept");
        final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(NestedPathResolutionEntity.class, labels, prefixes);

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("n0");
        when(rs.getInt(2)).thenReturn(42);
        when(rs.getObject(3)).thenReturn("n2");
        when(rs.getObject(4)).thenReturn("n3");
        when(rs.getObject(5)).thenReturn("n4");
        when(rs.getObject(6)).thenReturn("n5");
        when(rs.getObject(7)).thenReturn("n6");
        when(rs.getObject(8)).thenReturn("n7");
        when(rs.getString(9)).thenReturn("hello");

        final Object[] row = new Object[labels.size()];
        extractor.accept(rs, row);

        assertEquals(42, row[1]);
        assertEquals("hello", row[8]);
        verify(rs).getString(9);
    }

    @Test
    void primitiveScalarTargetsAcceptBoxedGetterValues() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(17);
        final Jdbc.BiRowMapper<Integer> mapper = Jdbc.BiRowMapper.builder().getInt("id").to(int.class);
        assertEquals(17, mapper.apply(mockResultSet, List.of("id")));
    }

    @ParameterizedTest
    @ValueSource(classes = { ImmutableList.class, ImmutableSet.class, ImmutableSortedSet.class, ImmutableNavigableSet.class })
    void finishingAnIncompatibleCollectionBufferCopiesItsContents(final Class<?> target) {
        final ArrayDeque<Integer> buffer = new ArrayDeque<>(List.of(3, 1, 3));

        final Collection<?> result = Jdbc.finishCollectionRow(target, buffer);
        buffer.clear();

        assertInstanceOf(target, result);
        assertEquals(target == ImmutableList.class ? List.of(3, 1, 3) : Set.of(1, 3), result);
        if (target == ImmutableSortedSet.class || target == ImmutableNavigableSet.class) {
            assertEquals(List.of(1, 3), List.copyOf(result));
        }
    }

    @ParameterizedTest
    @ValueSource(classes = { ImmutableSortedMap.class, ImmutableNavigableMap.class })
    void finishingAnUnsortedMapBufferCopiesAndOrdersItsEntries(final Class<?> target) {
        final Map<String, Integer> buffer = new LinkedHashMap<>();
        buffer.put("b", 2);
        buffer.put("a", 1);

        final Map<?, ?> result = Jdbc.finishMapRow(target, buffer);
        buffer.clear();

        assertInstanceOf(target, result);
        assertEquals(Map.of("a", 1, "b", 2), result);
        assertEquals(List.of("a", "b"), List.copyOf(result.keySet()));
    }

    @ParameterizedTest
    @ValueSource(classes = { ImmutableList.class, ImmutableMap.class, ImmutableSortedMap.class, ImmutableNavigableMap.class })
    void immutableRowTargetsWrapTheirCompletedBuffers(final Class<?> target) throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(10);
        when(mockResultSet.getObject(2)).thenReturn("Ada");
        when(mockResultSet.getInt(1)).thenReturn(12);
        final List<String> labels = List.of("id", "name");
        final boolean list = target == ImmutableList.class;

        final Object direct = Jdbc.BiRowMapper.to(target).apply(mockResultSet, labels);
        assertInstanceOf(target, direct);
        assertEquals(list ? List.of(10, "Ada") : Map.of("id", 10, "name", "Ada"), direct);

        final Object filtered = Jdbc.BiRowMapper.to(target, "name"::equals, name -> "person").apply(mockResultSet, labels);
        assertInstanceOf(target, filtered);
        assertEquals(list ? List.of("Ada") : Map.of("person", "Ada"), filtered);

        final Object configured = Jdbc.BiRowMapper.builder().getInt("id").to(target).apply(mockResultSet, labels);
        assertInstanceOf(target, configured);
        assertEquals(list ? List.of(12, "Ada") : Map.of("id", 12, "name", "Ada"), configured);
    }

    // BiRowMapper Tests
    @Test
    public void testBiRowMapperToArray() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Object[] result = Jdbc.BiRowMapper.TO_ARRAY.apply(mockResultSet, columnLabels);

        assertEquals(3, result.length);
        assertEquals(1, result[0]);
        assertEquals("John", result[1]);
        assertEquals(25, result[2]);
    }

    @Test
    public void testBiRowMapperToList() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        List<Object> result = Jdbc.BiRowMapper.TO_LIST.apply(mockResultSet, columnLabels);

        assertEquals(3, result.size());
        assertEquals(1, result.get(0));
        assertEquals("John", result.get(1));
        assertEquals(25, result.get(2));
    }

    @Test
    public void testBiRowMapperToMap() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Map<String, Object> result = Jdbc.BiRowMapper.TO_MAP.apply(mockResultSet, columnLabels);

        assertEquals(3, result.size());
        assertEquals(1, result.get("id"));
        assertEquals("John", result.get("name"));
        assertEquals(25, result.get("age"));
    }

    @Test
    public void testBiRowMapperToLinkedHashMap() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");

        List<String> columnLabels = Arrays.asList("id", "name");
        Map<String, Object> result = Jdbc.BiRowMapper.TO_LINKED_HASH_MAP.apply(mockResultSet, columnLabels);

        assertTrue(result instanceof LinkedHashMap);
        assertEquals(2, result.size());
    }

    @Test
    public void testBiRowMapperToEntityId() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");

        List<String> columnLabels = Arrays.asList("id", "name");
        EntityId result = Jdbc.BiRowMapper.TO_ENTITY_ID.apply(mockResultSet, columnLabels);

        assertNotNull(result);
        assertEquals(1, (Integer) result.get("id"));
        assertEquals("John", result.get("name"));
    }

    @Test
    public void testBiRowMapperAndThen() throws SQLException {
        Jdbc.BiRowMapper<String> mapper = (rs, cols) -> "test";
        Jdbc.BiRowMapper<Integer> composed = mapper.andThen(String::length);
        assertEquals(4, composed.apply(mockResultSet, Arrays.asList("col1")));
    }

    // deprecated BiRowMapper.toRowMapper() - lines 2760-2774
    @Test
    public void testBiRowMapperToRowMapper() throws SQLException {
        when(mockResultSet.getString("name")).thenReturn("Alice");

        Jdbc.BiRowMapper<String> biMapper = (rs, cols) -> rs.getString("name");
        @SuppressWarnings("deprecation")
        Jdbc.RowMapper<String> rowMapper = biMapper.toRowMapper();

        // first call initializes the column label list
        assertEquals("Alice", rowMapper.apply(mockResultSet));
        // second call uses cached column labels
        assertEquals("Alice", rowMapper.apply(mockResultSet));
    }

    @Test
    public void testRowMapperBuilder() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().getInt(1).getString(2).getInt(3).toArray();

        Object[] result = mapper.apply(mockResultSet);
        assertEquals(3, result.length);
        assertEquals(1, result[0]);
        assertEquals("John", result[1]);
        assertEquals(25, result[2]);
    }

    @Test
    public void testRowMapperBuilderToList() throws SQLException {
        when(mockResultSet.getBoolean(1)).thenReturn(true);
        when(mockResultSet.getDouble(2)).thenReturn(3.14);
        when(mockResultSet.getTimestamp(3)).thenReturn(new Timestamp(System.currentTimeMillis()));

        Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().getBoolean(1).getDouble(2).getTimestamp(3).toList();

        List<Object> result = mapper.apply(mockResultSet);
        assertEquals(3, result.size());
        assertEquals(true, result.get(0));
        assertEquals(3.14, result.get(1));
        assertNotNull(result.get(2));
    }

    @Test
    public void testRowMapperBuilderToMap() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);

        Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.RowMapper.builder().getInt(1).getString(2).getInt(3).toMap();

        Map<String, Object> result = mapper.apply(mockResultSet);
        assertEquals(3, result.size());
        assertEquals(1, result.get("id"));
        assertEquals("John", result.get("name"));
        assertEquals(25, result.get("age"));
    }

    @Test
    public void testRowMapperBuilderTo() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");

        Jdbc.RowMapper<String> mapper = Jdbc.RowMapper.builder().getInt(1).getString(2).to(arr -> arr.get(0) + "-" + arr.get(1));

        String result = mapper.apply(mockResultSet);
        assertEquals("1-John", result);
    }

    @Test
    public void testRowMapperBuilderSnapshotsConfigurationWhenBuilt() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.getInt(1)).thenReturn(42);
        when(mockResultSet.getString(1)).thenReturn("changed");

        final Jdbc.RowMapper.RowMapperBuilder builder = Jdbc.RowMapper.builder().getInt(1);
        final Jdbc.RowMapper<Object[]> mapper = builder.toArray();
        builder.getString(1);

        assertEquals(42, mapper.apply(mockResultSet)[0]);
    }

    @Test
    public void testBiRowMapperBuilder() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(20);

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.builder().getInt("id").getString("name").getInt("age").to(TestEntity.class);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        // Verify the builder-constructed mapper populated entity fields correctly
        assertEquals(1L, result.getId().longValue());
        assertEquals("John", result.getName());
        assertEquals(Integer.valueOf(20), result.getAge());
    }

    @Test
    public void testBiRowMapperBuilderSnapshotsConfigurationWhenBuilt() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(42);
        when(mockResultSet.getString(1)).thenReturn("changed");

        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().getInt("value");
        final Jdbc.BiRowMapper<Object[]> mapper = builder.to(Object[].class);
        builder.getString("value");

        assertEquals(42, mapper.apply(mockResultSet, Arrays.asList("value"))[0]);
    }

    @Test
    public void testBiRowMapperTypedArraysUseComponentTypeConversion() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(42);
        when(mockResultSet.getString(1)).thenReturn("42");

        final String[] direct = Jdbc.BiRowMapper.to(String[].class).apply(mockResultSet, Arrays.asList("value"));
        final String[] built = Jdbc.BiRowMapper.builder().to(String[].class).apply(mockResultSet, Arrays.asList("value"));

        assertEquals("42", direct[0]);
        assertEquals("42", built[0]);
    }

    @Test
    public void testBiRowMapperBuilder_ToEntity_WithDefaultGetter() throws SQLException {
        // Uses default GET_OBJECT getter → triggers rsColumnGetters[i] = ColumnGetter.forType(propType) path
        when(mockResultSet.getObject(1)).thenReturn(5L);
        when(mockResultSet.getObject(2)).thenReturn("Leo");
        when(mockResultSet.getObject(3)).thenReturn(30);

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.builder().to(TestEntity.class);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
    }

    @Test
    public void testBiRowMapperBuilder_ToEntity_UnmatchedIgnored() throws SQLException {
        // Unmatched column with ignoreUnmatchedColumns=true → columnLabels[i]=null then continue
        when(mockResultSet.getObject(1)).thenReturn(6L);
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.builder().to(TestEntity.class, true);
        List<String> columnLabels = Arrays.asList("id", "unknown_col", "age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertNull(result.getName()); // unknown_col skipped
    }

    @Test
    public void testBiRowMapperBuilder_ToScalarType() throws SQLException {
        // Non-array/list/map/bean type → single-column scalar path
        when(mockResultSet.getString(1)).thenReturn("scalar_value");

        Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.builder().to(String.class);
        List<String> columnLabels = Arrays.asList("value");

        String result = mapper.apply(mockResultSet, columnLabels);
        assertEquals("scalar_value", result);
    }

    @Test
    public void testBiRowMapperBuilder_ToList() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("Ivy");
        when(mockResultSet.getObject(3)).thenReturn(22);

        Jdbc.BiRowMapper<List> mapper = Jdbc.BiRowMapper.builder().to(List.class);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        List result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(3, result.size());
        assertEquals(1, result.get(0));
        assertEquals("Ivy", result.get(1));
    }

    @Test
    public void testBiRowMapperBuilder_ToMap() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(7);
        when(mockResultSet.getObject(2)).thenReturn("Jack");
        when(mockResultSet.getObject(3)).thenReturn(35);

        Jdbc.BiRowMapper<Map> mapper = Jdbc.BiRowMapper.builder().to(Map.class);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        Map result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(3, result.size());
        assertEquals(7, result.get("id"));
        assertEquals("Jack", result.get("name"));
    }

    @Test
    public void testRowMapperAllBuilderMethods() throws SQLException {
        // Test all builder methods
        when(mockResultSet.getBoolean(1)).thenReturn(true);
        when(mockResultSet.getByte(2)).thenReturn((byte) 10);
        when(mockResultSet.getShort(3)).thenReturn((short) 100);
        when(mockResultSet.getFloat(4)).thenReturn(1.5f);
        when(mockResultSet.getBigDecimal(5)).thenReturn(new BigDecimal("123.45"));
        when(mockResultSet.getDate(6)).thenReturn(new Date(System.currentTimeMillis()));
        when(mockResultSet.getTime(7)).thenReturn(new Time(System.currentTimeMillis()));
        when(mockResultSet.getObject(8)).thenReturn("object");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(8);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder()
                .getBoolean(1)
                .getByte(2)
                .getShort(3)
                .getFloat(4)
                .getBigDecimal(5)
                .getDate(6)
                .getTime(7)
                .getObject(8)
                .toArray();

        Object[] result = mapper.apply(mockResultSet);
        assertEquals(8, result.length);
        assertEquals(true, result[0]);
        assertEquals((byte) 10, result[1]);
        assertEquals((short) 100, result[2]);
        assertEquals(1.5f, result[3]);
        assertEquals(new BigDecimal("123.45"), result[4]);
        assertNotNull(result[5]); // Date
        assertNotNull(result[6]); // Time
        assertEquals("object", result[7]);
    }

    @Test
    public void testBiRowMapperAllBuilderMethods() throws SQLException {
        when(mockResultSet.getBoolean(1)).thenReturn(false);
        when(mockResultSet.getByte(2)).thenReturn((byte) 20);
        when(mockResultSet.getShort(3)).thenReturn((short) 200);
        when(mockResultSet.getInt(4)).thenReturn(400);
        when(mockResultSet.getLong(5)).thenReturn(500L);
        when(mockResultSet.getFloat(6)).thenReturn(2.5f);
        when(mockResultSet.getDouble(7)).thenReturn(3.14);
        when(mockResultSet.getBigDecimal(8)).thenReturn(new BigDecimal("456.78"));
        when(mockResultSet.getString(9)).thenReturn("builder");
        Date date = new Date(System.currentTimeMillis());
        Time time = new Time(System.currentTimeMillis());
        Timestamp timestamp = new Timestamp(System.currentTimeMillis());
        when(mockResultSet.getDate(10)).thenReturn(date);
        when(mockResultSet.getTime(11)).thenReturn(time);
        when(mockResultSet.getTimestamp(12)).thenReturn(timestamp);
        when(mockResultSet.getObject(13)).thenReturn("object");
        when(mockResultSet.getString(14)).thenReturn("typed");

        Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder();

        Jdbc.BiRowMapper<Object[]> mapper = builder.getBoolean("active")
                .getByte("byteVal")
                .getShort("shortVal")
                .getInt("intVal")
                .getLong("longVal")
                .getFloat("floatVal")
                .getDouble("doubleVal")
                .getBigDecimal("decimal")
                .getString("name")
                .getDate("date")
                .getTime("time")
                .getTimestamp("timestamp")
                .getObject("object")
                .getObject("typed", String.class)
                .to(Object[].class);

        Object[] result = mapper.apply(mockResultSet, Arrays.asList("active", "byteVal", "shortVal", "intVal", "longVal", "floatVal", "doubleVal", "decimal",
                "name", "date", "time", "timestamp", "object", "typed"));

        assertEquals(false, result[0]);
        assertEquals((byte) 20, result[1]);
        assertEquals((short) 200, result[2]);
        assertEquals(400, result[3]);
        assertEquals(500L, result[4]);
        assertEquals(2.5f, result[5]);
        assertEquals(3.14, result[6]);
        assertEquals(new BigDecimal("456.78"), result[7]);
        assertEquals("builder", result[8]);
        assertEquals(date, result[9]);
        assertEquals(time, result[10]);
        assertEquals(timestamp, result[11]);
        assertEquals("object", result[12]);
        assertEquals("typed", result[13]);
    }

    // RowMapper.builder().getLong(int) - line 2167: getLong configures column 1 to use GET_LONG
    @Test
    public void testRowMapperBuilder_GetLongByIndex() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.getLong(1)).thenReturn(42L);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().getLong(1).toArray();
        Object[] result = mapper.apply(mockResultSet);

        assertEquals(1, result.length);
        assertEquals(42L, result[0]);
    }

    @Test
    public void testRowMapperBuilder_GetObjectByIndexAndType() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("hello");
        when(mockResultSet.getObject(2)).thenReturn(null);
        when(mockResultSet.getObject(3)).thenReturn(null);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().getObject(1, String.class).toArray();
        Object[] result = mapper.apply(mockResultSet);

        assertEquals(3, result.length);
        assertEquals("hello", result[0]);
    }

    @Test
    public void testRowMapperBuilder_ToFinisher() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Alice");
        when(mockResultSet.getObject(3)).thenReturn(30);

        Jdbc.RowMapper<String> mapper = Jdbc.RowMapper.builder().to((columnLabels, row) -> columnLabels.get(1) + "=" + row.get(1));

        String result = mapper.apply(mockResultSet);
        assertEquals("name=Alice", result);
    }

    // Bug: BiRowMapperBuilder.initColumnGetter undercounted missing configured columns when
    // a duplicate ResultSet column matched the same configured key twice — so the misuse went
    // undetected and downstream code silently dropped the unmatched configuration.
    @Test
    public void testBiRowMapperBuilder_DuplicateRsColumnHidesMissingConfig() {
        Jdbc.BiRowMapper<List> mapper = Jdbc.BiRowMapper.builder().getInt("col1").getString("col2").to(List.class);

        // RS has [col1, col1] — col2 is configured but missing from the result set.
        // Must throw IAE pointing at col2, not silently succeed.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, Arrays.asList("col1", "col1")));
        assertTrue(ex.getMessage().contains("col2"), "Expected message to mention col2: " + ex.getMessage());
    }

    @Test
    public void testBiRowMapperBuilderTo_RecordClassMapsColumns() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("Grace");
        when(mockResultSet.getString(2)).thenReturn("Hopper");

        final Jdbc.BiRowMapper<NameRecord> mapper = Jdbc.BiRowMapper.builder().getString("firstName").getString("lastName").to(NameRecord.class);
        final NameRecord result = mapper.apply(mockResultSet, Arrays.asList("firstName", "lastName"));

        assertEquals(new NameRecord("Grace", "Hopper"), result);
    }

    @Test
    public void testBiRowMapperRepeatedlyRejectsUnmatchedColumns() throws SQLException {
        final List<Jdbc.BiRowMapper<TestEntity>> mappers = List.of(Jdbc.BiRowMapper.to(TestEntity.class),
                Jdbc.BiRowMapper.to(TestEntity.class, Map.of("unused", "name")), Jdbc.BiRowMapper.builder().to(TestEntity.class));
        for (final Jdbc.BiRowMapper<TestEntity> mapper : mappers) {
            final IllegalArgumentException first = assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, List.of("unmatched")));
            final IllegalArgumentException second = assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, List.of("unmatched")));
            assertEquals(first.getMessage(), second.getMessage());
        }
        verify(mockResultSet, never()).getObject(anyInt());
    }

    @Test
    public void testRowMapperBuilderRejectsNullFinishers() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.RowMapper.builder().to((Throwables.Function<DisposableObjArray, Object, SQLException>) null));
        assertThrows(IllegalArgumentException.class,
                () -> Jdbc.RowMapper.builder().to((Throwables.BiFunction<List<String>, DisposableObjArray, Object, SQLException>) null));
    }

    @Test
    public void testBiRowMapperBuilderWithNullDefaultGetter() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.builder(null));
    }

    // Bug: BiRowMapperBuilder.to(scalarClass) crashed with AIOBE on a 0-column ResultSet
    // (rsColumnGetters[0] was indexed before the multi-column guard fired).
    @Test
    public void testBiRowMapperBuilder_ToScalarType_EmptyColumnsThrowsIAE() {
        Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.builder().to(String.class);

        Throwable thrown = assertThrows(Throwable.class, () -> mapper.apply(mockResultSet, new ArrayList<>()));
        // Must be the "multiple columns" IAE, not an ArrayIndexOutOfBoundsException.
        assertTrue(thrown instanceof IllegalArgumentException, "Expected IllegalArgumentException but got: " + thrown);
    }

    @Test
    public void testBiRowMapperBuilder_ToNullTargetClassThrowsIAE() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.builder().to(null));
        assertTrue(ex.getMessage().contains("targetClass"));
    }

    @Test
    public void testBiRowMapperBuilder_ToEntity_UnmatchedThrows() {
        // Unmatched column with ignoreUnmatchedColumns=false → throws IllegalArgumentException
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.builder().to(TestEntity.class, false);
        List<String> columnLabels = Arrays.asList("unknown_col");

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, columnLabels));
    }

    @Test
    public void testBiRowMapperBuilder_ToScalarType_MultiColumnThrows() throws SQLException {
        // Scalar type with multiple columns → throws
        Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.builder().to(String.class);

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, Arrays.asList("col1", "col2")));
    }

    @Test
    public void testBiRowMapperBuilder_UnknownColumnThrows() throws SQLException {
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.builder().getString("nonexistent").to(TestEntity.class);

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, Arrays.asList("id", "name", "age")));
    }

    @Test
    public void testRowMapperBuilder_ConfiguredIndexBeyondColumnCountThrowsIAE() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().getInt(3).toArray();

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet));
        assertTrue(ex.getMessage().contains("3"), "Expected message to mention missing configured index 3: " + ex.getMessage());
    }

    @Test
    public void testRowMapperCombine2() throws SQLException {
        when(mockResultSet.getInt("id")).thenReturn(1);
        when(mockResultSet.getString("name")).thenReturn("John");

        Jdbc.RowMapper<Integer> firstMapper = rs -> rs.getInt("id");
        Jdbc.RowMapper<String> secondMapper = rs -> rs.getString("name");
        Jdbc.RowMapper<Tuple2<Integer, String>> combined = Jdbc.RowMapper.combine(firstMapper, secondMapper);

        Tuple2<Integer, String> result = combined.apply(mockResultSet);
        assertEquals(1, result._1);
        assertEquals("John", result._2);
    }

    @Test
    public void testRowMapperCombine3() throws SQLException {
        when(mockResultSet.getInt("id")).thenReturn(1);
        when(mockResultSet.getString("name")).thenReturn("John");
        when(mockResultSet.getInt("age")).thenReturn(25);

        Jdbc.RowMapper<Integer> firstMapper = rs -> rs.getInt("id");
        Jdbc.RowMapper<String> secondMapper = rs -> rs.getString("name");
        Jdbc.RowMapper<Integer> thirdMapper = rs -> rs.getInt("age");
        Jdbc.RowMapper<Tuple3<Integer, String, Integer>> combined = Jdbc.RowMapper.combine(firstMapper, secondMapper, thirdMapper);

        Tuple3<Integer, String, Integer> result = combined.apply(mockResultSet);
        assertEquals(1, result._1);
        assertEquals("John", result._2);
        assertEquals(25, result._3);
    }

    @Test
    public void testBiRowMapperCombine2() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");

        Jdbc.BiRowMapper<Integer> firstMapper = (rs, cols) -> rs.getInt(1);
        Jdbc.BiRowMapper<String> secondMapper = (rs, cols) -> rs.getString(2);
        Jdbc.BiRowMapper<Tuple2<Integer, String>> combined = Jdbc.BiRowMapper.combine(firstMapper, secondMapper);

        List<String> columnLabels = Arrays.asList("id", "name");
        Tuple2<Integer, String> result = combined.apply(mockResultSet, columnLabels);
        assertEquals(1, result._1);
        assertEquals("John", result._2);
    }

    @Test
    public void testBiRowMapperCombine3() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);

        Jdbc.BiRowMapper<Integer> firstMapper = (rs, cols) -> rs.getInt(1);
        Jdbc.BiRowMapper<String> secondMapper = (rs, cols) -> rs.getString(2);
        Jdbc.BiRowMapper<Integer> thirdMapper = (rs, cols) -> rs.getInt(3);
        Jdbc.BiRowMapper<Tuple3<Integer, String, Integer>> combined = Jdbc.BiRowMapper.combine(firstMapper, secondMapper, thirdMapper);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Tuple3<Integer, String, Integer> result = combined.apply(mockResultSet, columnLabels);
        assertEquals(1, result._1);
        assertEquals("John", result._2);
        assertEquals(25, result._3);
    }

    @Test
    public void testRowMapperAndThen() throws SQLException {
        when(mockResultSet.getString("name")).thenReturn("John");

        Jdbc.RowMapper<String> mapper = rs -> rs.getString("name");
        Jdbc.RowMapper<Integer> composed = mapper.andThen(String::length);
        assertEquals(4, composed.apply(mockResultSet));
    }

    // RowMapper Tests
    @Test
    public void testRowMapperApply() throws SQLException {
        when(mockResultSet.getString("name")).thenReturn("John");

        Jdbc.RowMapper<String> mapper = rs -> rs.getString("name");
        assertEquals("John", mapper.apply(mockResultSet));
    }

    @Test
    public void testRowMapperToBiRowMapper() throws SQLException {
        when(mockResultSet.getString("name")).thenReturn("John");

        Jdbc.RowMapper<String> mapper = rs -> rs.getString("name");
        Jdbc.BiRowMapper<String> biMapper = mapper.toBiRowMapper();
        assertEquals("John", biMapper.apply(mockResultSet, Arrays.asList("name")));
    }

    @Test
    public void testBiRowMapperTo() throws SQLException {
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);
        // BiRowMapper.to() internally uses getObject to read column values
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        // Verify the mapper populated the entity fields from the ResultSet
        assertEquals(Long.valueOf(1L), result.getId());
        assertEquals("John", result.getName());
        assertEquals(Integer.valueOf(25), result.getAge());
    }

    @Test
    public void testBiRowMapperToWithIgnoreNocountMatchBetweenedColumns() throws SQLException {
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);
        when(mockResultSet.getString(4)).thenReturn("extra");
        // BiRowMapper.to() internally uses getObject to read column values
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);
        when(mockResultSet.getObject(4)).thenReturn("extra");

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, true);
        List<String> columnLabels = Arrays.asList("id", "name", "age", "extra_column");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(4);
        when(mockResultSetMetaData.getColumnLabel(4)).thenReturn("extra_column");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        // Verify known fields are mapped despite extra unmatched column
        assertEquals(Long.valueOf(1L), result.getId());
        assertEquals("John", result.getName());
        assertEquals(Integer.valueOf(25), result.getAge());
    }

    @Test
    public void testBiRowMapper_ToWithColumnFilterAndConverter() throws SQLException {
        when(mockResultSet.getString(2)).thenReturn("Carol");

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, col -> col.equals("name"), col -> col);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        TestEntity result = mapper.apply(mockResultSet, columnLabels);

        assertNotNull(result);
        assertEquals("Carol", result.getName());
        assertNull(result.getId());
        assertNull(result.getAge());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBiRowMapper_ToObjectArray_WithFilter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Diana");
        when(mockResultSet.getObject(3)).thenReturn(25);

        // filter: only include "name" column; converter: identity
        Jdbc.BiRowMapper<Object[]> mapper = Jdbc.BiRowMapper.to(Object[].class, col -> col.equals("name"), col -> col, false);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Object[] result = mapper.apply(mockResultSet, columnLabels);

        assertNotNull(result);
        assertEquals(3, result.length);
        assertNull(result[0]); // id filtered out
        assertEquals("Diana", result[1]);
        assertNull(result[2]); // age filtered out
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBiRowMapper_ToList_WithFilter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(2L);
        when(mockResultSet.getObject(2)).thenReturn("Eric");
        when(mockResultSet.getObject(3)).thenReturn(30);

        // filter: only "id" and "name"; converter: identity
        Jdbc.BiRowMapper<List> mapper = Jdbc.BiRowMapper.to(List.class, col -> !col.equals("age"), col -> col, false);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        List result = mapper.apply(mockResultSet, columnLabels);

        assertNotNull(result);
        assertEquals(2, result.size());
        assertEquals(2L, result.get(0));
        assertEquals("Eric", result.get(1));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBiRowMapper_ToMap_WithFilter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(3L);
        when(mockResultSet.getObject(2)).thenReturn("Fiona");
        when(mockResultSet.getObject(3)).thenReturn(28);

        // filter: only "name"; converter: uppercase
        Jdbc.BiRowMapper<Map> mapper = Jdbc.BiRowMapper.to(Map.class, col -> col.equals("name"), col -> col.toUpperCase(), false);

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Map result = mapper.apply(mockResultSet, columnLabels);

        assertNotNull(result);
        assertEquals(1, result.size());
        assertEquals("Fiona", result.get("NAME"));
    }

    @Test
    public void testBiRowMapperToPrefixMapSnapshotsConfiguration() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("9");

        final Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("u", "user");
        final Jdbc.BiRowMapper<NestedEntity> mapper = Jdbc.BiRowMapper.to(NestedEntity.class, prefixMap);
        prefixMap.put("u", "missing");

        final NestedEntity result = mapper.apply(mockResultSet, Arrays.asList("u.id"));

        assertEquals(9L, result.getUser().getId());
    }

    @Test
    void prefixMapper_reusesLabelsAcrossCursorsAndRejectsScalarTargets() throws SQLException {
        final Map<String, String> prefixes = Map.of("u", "user");
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(String.class, prefixes));
        final var mapper = Jdbc.BiRowMapper.to(NestedEntity.class, prefixes);
        final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(NestedEntity.class, prefixes);
        final var next = Mockito.mock(java.sql.ResultSet.class);
        when(mockResultSet.getObject(1)).thenReturn("7");
        when(next.getObject(1)).thenReturn("8");
        when(next.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("u.id");

        assertEquals(7L, mapper.apply(mockResultSet, List.of("u.id")).getUser().getId());
        assertEquals(8L, mapper.apply(next, List.of("u.id")).getUser().getId());
        final Object[] output = new Object[1];
        extractor.accept(next, output);
        assertEquals(8L, output[0]);
    }

    @Test
    public void prefixSnapshotsRetainCaseInsensitiveLookupForDriverNormalizedLabels() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("9");
        final Map<String, String> prefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        prefixes.put("u", "user");
        final List<String> labels = List.of("U.id");
        final Jdbc.BiRowMapper<NestedEntity> mapper = Jdbc.BiRowMapper.to(NestedEntity.class, prefixes);
        final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(NestedEntity.class, labels, prefixes);
        prefixes.clear();

        final Object[] row = new Object[1];
        extractor.accept(mockResultSet, row);
        assertEquals(9L, row[0]);
        assertEquals(9L, mapper.apply(mockResultSet, labels).getUser().getId());
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_UnmatchedColumn_IgnoreUnmatched() throws SQLException {
        // Columns that don't match any property → columnLabels[i] = null → continue in row loop
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Test");
        when(mockResultSet.getObject(3)).thenReturn(null);

        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("u_", "");

        // non-empty prefix map, ignoreUnmatchedColumns=true, all columns unmatched
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, prefixMap, true);
        List<String> columnLabels = Arrays.asList("u_id", "u_name", "u_age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        // all columns were unmatched/null → entity has no fields set
        assertNotNull(result);
        assertNull(result.getId());
        assertNull(result.getName());
        assertNull(result.getAge());
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_MixedColumns_DirectAndUnmatched() throws SQLException {
        // Some columns match directly, some are unmatched (ignoreUnmatched=true)
        when(mockResultSet.getObject(1)).thenReturn(7L);
        when(mockResultSet.getString(2)).thenReturn("Mixed");

        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("x_", "");

        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, prefixMap, true);
        // "id" and "name" match directly; "x_unknown" is unmatched
        List<String> columnLabels = Arrays.asList("id", "name", "x_unknown");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(7L, result.getId());
        assertEquals("Mixed", result.getName());
        assertNull(result.getAge());
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_Column2FieldNameMap() throws SQLException {
        // "first_name" doesn't directly match prop "firstName", but column2FieldNameMap maps it.
        // Using a non-empty prefix map forces the prefix-map code path (lines 3279-3365).
        when(mockResultSet.getString(1)).thenReturn("Alice");

        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("unused_", ""); // non-empty, triggers prefix-map branch

        Jdbc.BiRowMapper<CamelCaseEntity> mapper = Jdbc.BiRowMapper.to(CamelCaseEntity.class, prefixMap, false);
        List<String> columnLabels = Arrays.asList("first_name");

        CamelCaseEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals("Alice", result.getFirstName());
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_Column2FieldNameMapIgnoreUnmatched() throws SQLException {
        // Column labels with both a directly-matched prop and a column2FieldNameMap-matched prop.
        when(mockResultSet.getString(1)).thenReturn("Bob");
        when(mockResultSet.getObject(2)).thenReturn(99);

        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("x_", "");

        Jdbc.BiRowMapper<CamelCaseEntity> mapper = Jdbc.BiRowMapper.to(CamelCaseEntity.class, prefixMap, true);
        List<String> columnLabels = Arrays.asList("first_name", "total_count");

        CamelCaseEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals("Bob", result.getFirstName());
    }

    @Test
    public void testBiRowMapper_To4Arg_EntityClass_Column2FieldNameMap() throws SQLException {
        // 4-arg BiRowMapper.to(entityClass, filter, converter, ignoreUnmatched) with entity path.
        // column "first_name" doesn't directly match "firstName", but column2FieldNameMap maps it.
        when(mockResultSet.getString(1)).thenReturn("Dave");

        Jdbc.BiRowMapper<CamelCaseEntity> mapper = Jdbc.BiRowMapper.to(CamelCaseEntity.class, null, null, false);
        List<String> columnLabels = Arrays.asList("first_name");

        CamelCaseEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals("Dave", result.getFirstName());
    }

    // Static BiRowMapper.to(class, filter, converter, ignoreUnmatchedColumns=true): a non-trivial
    // filter/converter routes mapping through the full bean block, and an unmatched column is nulled
    // out and skipped rather than throwing (Jdbc L3197).
    @Test
    public void testBiRowMapperTo_FilterConverter_UnmatchedIgnored() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(6L);
        when(mockResultSet.getObject(3)).thenReturn(25);

        final java.util.function.Predicate<String> filter = s -> true;
        final java.util.function.Function<String, String> converter = s -> s;
        final Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, filter, converter, true);

        final TestEntity result = mapper.apply(mockResultSet, Arrays.asList("id", "unknown_col", "age"));

        assertNotNull(result);
        assertNull(result.getName()); // unknown_col was skipped, leaving name unset
    }

    @Test
    public void testBiRowMapperTo_RecordClassMapsColumns() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("Ada");
        when(mockResultSet.getString(2)).thenReturn("Lovelace");

        final Jdbc.BiRowMapper<NameRecord> mapper = Jdbc.BiRowMapper.to(NameRecord.class);
        final NameRecord result = mapper.apply(mockResultSet, Arrays.asList("firstName", "lastName"));

        assertEquals(new NameRecord("Ada", "Lovelace"), result);
    }

    @Test
    public void testBiRowMapperToBeanWithNullReturningConverter() throws SQLException {
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);
        // BiRowMapper.to() internally uses getObject to read column values
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        // A converter that returns null signals "skip this column". Before the fix the bean branch
        // dereferenced the null label (columnLabels[i].toLowerCase()) and threw NPE on the first row;
        // the Array/List/Map sibling branches already defended this case. With ignoreUnmatchedColumns
        // the null-converter column must be skipped, and the matched columns populated normally.
        final Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, null, c -> c.startsWith("_") ? null : c, true);
        final List<String> columnLabels = Arrays.asList("id", "name", "age", "_internal");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(4);
        when(mockResultSetMetaData.getColumnLabel(4)).thenReturn("_internal");

        final TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(Long.valueOf(1L), result.getId());
        assertEquals("John", result.getName());
        assertEquals(Integer.valueOf(25), result.getAge());
    }

    @Test
    public void testBiRowMapper_ToScalarType_NullFilter() throws SQLException {
        // Scalar type with null filter/converter → stateful single-column BiRowMapper
        when(mockResultSet.getString(1)).thenReturn("hello");

        Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.to(String.class, null, null, false);
        List<String> columnLabels = Arrays.asList("value");

        String result = mapper.apply(mockResultSet, columnLabels);
        assertEquals("hello", result);
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_EmptyPrefix() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(4L);
        when(mockResultSet.getString(2)).thenReturn("George");
        when(mockResultSet.getObject(3)).thenReturn(35);

        // empty prefix map → delegates to 2-arg to(entityClass, ignoreUnmatched)
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, new HashMap<>());
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_NonEmpty_IgnoreUnmatched() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(5L);
        when(mockResultSet.getString(2)).thenReturn("Hannah");
        when(mockResultSet.getObject(3)).thenReturn(40);

        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("u_", "");

        // non-empty prefix map, ignoreUnmatched=true
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, prefixMap, true);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        TestEntity result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
    }

    @Test
    public void testBiRowMapper_ToList_WithNullFilter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(6L);
        when(mockResultSet.getObject(2)).thenReturn("Ivan");
        when(mockResultSet.getObject(3)).thenReturn(22);

        // null filter with null converter → simple List lambda path (lines 2993-3003)
        Jdbc.BiRowMapper<List> mapper = Jdbc.BiRowMapper.to(List.class, null, null, false);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        List result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(3, result.size());
    }

    @Test
    public void testBiRowMapper_ToMap_WithNullFilter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(7L);
        when(mockResultSet.getObject(2)).thenReturn("Jana");
        when(mockResultSet.getObject(3)).thenReturn(33);

        // null filter with null converter → simple Map lambda path (lines 3042-3060)
        Jdbc.BiRowMapper<Map> mapper = Jdbc.BiRowMapper.to(Map.class, null, null, false);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        Map result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(3, result.size());
    }

    @Test
    public void testBiRowMapperRetriesFailedColumnConfiguration() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("Alice");
        when(mockResultSet.getObject(2)).thenReturn(42);
        when(mockResultSet.getString(1)).thenReturn("Alice");
        when(mockResultSet.getInt(2)).thenReturn(42);
        final List<String> labels = List.of("source_name", "source_age");

        for (final Class<?> targetClass : List.of(Object[].class, List.class, Map.class, TestEntity.class)) {
            for (final boolean failInFilter : new boolean[] { false, true }) {
                final java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
                final IllegalStateException failure = new IllegalStateException("column configuration failed");
                final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(targetClass, label -> {
                    if (failInFilter && label.equals("source_age") && fail.getAndSet(false)) {
                        throw failure;
                    }
                    return true;
                }, label -> {
                    if (!failInFilter && label.equals("source_age") && fail.getAndSet(false)) {
                        throw failure;
                    }
                    return label.substring("source_".length());
                });

                assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(mockResultSet, labels)));
                final Object result = mapper.apply(mockResultSet, labels);
                if (result instanceof final Object[] values) {
                    assertEquals(List.of("Alice", 42), Arrays.asList(values));
                } else if (result instanceof final List<?> values) {
                    assertEquals(List.of("Alice", 42), values);
                } else if (result instanceof final Map<?, ?> values) {
                    assertEquals(Map.of("name", "Alice", "age", 42), values);
                } else {
                    final TestEntity entity = (TestEntity) result;
                    assertEquals("Alice", entity.getName());
                    assertEquals(42, entity.getAge());
                }
            }
        }
    }

    @Test
    public void testBiRowMapper_ToScalarType_MultiColumnThrows() throws SQLException {
        // Scalar type with null filter/converter and multiple columns → throws
        Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.to(String.class, null, null, false);
        List<String> columnLabels = Arrays.asList("col1", "col2");

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, columnLabels));
    }

    @Test
    public void testBiRowMapper_ToScalarType_WithFilterThrows() {
        // Scalar type with non-null filter → throws immediately
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(String.class, col -> true, null, false));
    }

    @Test
    public void testBiRowMapper_ToPrefixMap_UnmatchedColumn_ThrowsException() throws SQLException {
        Map<String, String> prefixMap = new HashMap<>();
        prefixMap.put("x_", "");

        // non-empty prefix map, ignoreUnmatchedColumns=false → throws on unmatched column
        Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, prefixMap, false);
        List<String> columnLabels = Arrays.asList("x_unknown");

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, columnLabels));
    }

    // Static BiRowMapper.to with ignoreUnmatchedColumns=false throws on an unmatched column.
    @Test
    public void testBiRowMapperTo_FilterConverter_UnmatchedThrows() throws SQLException {
        final java.util.function.Predicate<String> filter = s -> true;
        final java.util.function.Function<String, String> converter = s -> s;
        final Jdbc.BiRowMapper<TestEntity> mapper = Jdbc.BiRowMapper.to(TestEntity.class, filter, converter, false);

        assertThrows(IllegalArgumentException.class, () -> mapper.apply(mockResultSet, Arrays.asList("id", "unknown_col", "age")));
    }

    @Test
    public void testRowMapperToArray() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT);
        Object[] result = mapper.apply(mockResultSet);

        assertEquals(3, result.length);
        assertEquals(1, result[0]);
        assertEquals("John", result[1]);
        assertEquals(25, result[2]);
    }

    @Test
    public void testBiRowMapperToArray2() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");

        Jdbc.BiRowMapper<Object[]> mapper = Jdbc.BiRowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT);
        List<String> columnLabels = Arrays.asList("id", "name");

        Object[] result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.length);
        assertEquals(1, result[0]);
        assertEquals("John", result[1]);
    }

    @Test
    public void testStatefulMappers() throws SQLException {
        // Test that stateful mappers maintain state across invocations
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getInt(1)).thenReturn(100);
        when(mockResultSet.getString(2)).thenReturn("test");

        Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT);

        // First invocation
        Object[] result1 = mapper.apply(mockResultSet);
        assertEquals(3, result1.length);

        // Second invocation should reuse internal state
        when(mockResultSet.getObject(1)).thenReturn(200);
        Object[] result2 = mapper.apply(mockResultSet);
        assertEquals(3, result2.length);
        assertEquals(200, result2[0]);
    }

    @Test
    public void testRowMapperToCollection() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.RowMapper<Set<Object>> mapper = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> new HashSet<>());
        Set<Object> result = mapper.apply(mockResultSet);

        assertEquals(3, result.size());
        assertTrue(result.contains(1));
        assertTrue(result.contains("John"));
        assertTrue(result.contains(25));
    }

    @Test
    public void testBiRowMapperToCollection() throws SQLException {
        when(mockResultSet.getInt(1)).thenReturn(10);
        when(mockResultSet.getInt(2)).thenReturn(20);

        Jdbc.BiRowMapper<Set<Object>> mapper = Jdbc.BiRowMapper.toCollection(Jdbc.ColumnGetter.GET_INT, size -> new HashSet<>());
        List<String> columnLabels = Arrays.asList("val1", "val2");

        Set<Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.size());
        assertTrue(result.contains(10));
        assertTrue(result.contains(20));
    }

    @Test
    public void testRowMapperToDisposableObjArray() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray();
        DisposableObjArray result = mapper.apply(mockResultSet);

        assertEquals(3, result.length());
        assertEquals(1, result.get(0));
        assertEquals("John", result.get(1));
        assertEquals(25, result.get(2));
    }

    @Test
    public void testRowMapperToDisposableObjArray_WithEntityClass() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(2L);
        when(mockResultSet.getString(2)).thenReturn("Nina");
        when(mockResultSet.getObject(3)).thenReturn(27);

        Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray(TestEntity.class);
        DisposableObjArray result = mapper.apply(mockResultSet);

        assertNotNull(result);
        assertEquals(3, result.length());
    }

    @Test
    public void testBiRowMapperToDisposableObjArray() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.BiRowMapper<DisposableObjArray> mapper = Jdbc.BiRowMapper.toDisposableObjArray();
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        DisposableObjArray result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(3, result.length());
        assertEquals(1, result.get(0));
        assertEquals("John", result.get(1));
        assertEquals(25, result.get(2));
    }

    @Test
    public void testBiRowMapperToDisposableObjArray_WithEntityClass() throws SQLException {
        when(mockResultSet.getString(2)).thenReturn("Helen");
        when(mockResultSet.getObject(1)).thenReturn(5L);
        when(mockResultSet.getObject(3)).thenReturn(32);

        Jdbc.BiRowMapper<DisposableObjArray> mapper = Jdbc.BiRowMapper.toDisposableObjArray(TestEntity.class);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        DisposableObjArray result = mapper.apply(mockResultSet, columnLabels);
        assertNotNull(result);
        assertEquals(3, result.length());
    }

    // RowMapper.toDisposableObjArray(entityClass): "user_name" resolves to field "userName" via the
    // @Column map; an "unknown" column stays unmapped (columnTypes[i]==null -> getColumnValue path).
    @Test
    public void testRowMapperToDisposableObjArray_WithColumnAnnotation() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("user_name");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("unknown");
        when(mockResultSet.getObject(3)).thenReturn("x");

        final Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray(MappedColumnEntity.class);
        final DisposableObjArray arr = mapper.apply(mockResultSet);

        assertNotNull(arr);
        assertEquals(3, arr.length());
        // The unmapped column falls back to JdbcUtil.getColumnValue.
        assertEquals("x", arr.get(2));
    }

    @Test
    public void testRowMapperColumnLookupIsLocaleIndependent() throws SQLException {
        final Locale previousLocale = Locale.getDefault();

        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
            when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("USER_ID");
            when(mockResultSet.getObject(1)).thenReturn("7");

            final Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray(LocaleMappedEntity.class);
            final DisposableObjArray row = mapper.apply(mockResultSet);

            assertEquals(7L, row.get(0));
        } finally {
            Locale.setDefault(previousLocale);
        }
    }

    @Test
    public void testRowMapperToList() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.toList(Jdbc.ColumnGetter.GET_OBJECT);
        List<Object> result = mapper.apply(mockResultSet);

        assertEquals(3, result.size());
        assertEquals(1, result.get(0));
        assertEquals("John", result.get(1));
        assertEquals(25, result.get(2));
    }

    @Test
    public void testBiRowMapperToList2() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("John");
        when(mockResultSet.getString(2)).thenReturn("Doe");

        Jdbc.BiRowMapper<List<Object>> mapper = Jdbc.BiRowMapper.toList(Jdbc.ColumnGetter.GET_STRING);
        List<String> columnLabels = Arrays.asList("first_name", "last_name");

        List<Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.size());
        assertEquals("John", result.get(0));
        assertEquals("Doe", result.get(1));
    }

    //    @Test
    //    public void testBiRowMapperToMapWithValueFilter() throws SQLException {
    //        when(mockResultSet.getObject(1)).thenReturn(1);
    //        when(mockResultSet.getObject(2)).thenReturn(null);
    //        when(mockResultSet.getObject(3)).thenReturn("John");
    //
    //        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Fn.p(value -> value != null));
    //        List<String> columnLabels = Arrays.asList("id", "email", "name");
    //
    //        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
    //        assertEquals(2, result.size());
    //        assertEquals(1, result.get("id"));
    //        assertEquals("John", result.get("name"));
    //        assertFalse(result.containsKey("email"));
    //    }

    @Test
    public void testBiRowMapperToMapWithBiPredicate() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("secret");
        when(mockResultSet.getObject(3)).thenReturn("John");

        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> !key.startsWith("_") && value != null, IntFunctions.ofTreeMap());
        List<String> columnLabels = Arrays.asList("id", "_secret", "name");

        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
        assertTrue(result instanceof TreeMap);
        assertEquals(2, result.size());
        assertEquals(1, result.get("id"));
        assertEquals("John", result.get("name"));
        assertFalse(result.containsKey("_secret"));
    }

    @Test
    public void testBiRowMapperToMapWithColumnNameConverter() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("John");

        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Fn.f(colName -> colName.toString().toUpperCase()));
        List<String> columnLabels = Arrays.asList("id", "name");

        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.size());
        assertEquals(1, result.get("ID"));
        assertEquals("John", result.get("NAME"));
    }

    @Test
    public void testBiRowMapperToMap_WithRowExtractor() throws SQLException {
        Jdbc.RowExtractor extractor = (rs, output) -> {
            output[0] = rs.getObject(1);
            output[1] = rs.getObject(2);
            output[2] = rs.getObject(3);
        };
        when(mockResultSet.getObject(1)).thenReturn(10);
        when(mockResultSet.getObject(2)).thenReturn("Eve");
        when(mockResultSet.getObject(3)).thenReturn(null);

        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor);
        List<String> columnLabels = Arrays.asList("id", "name", "age");

        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(3, result.size());
        assertEquals(10, result.get("id"));
        assertEquals("Eve", result.get("name"));
        assertNull(result.get("age"));
    }

    @Test
    public void testBiRowMapperToMap_WithRowExtractorAndValueFilter() throws SQLException {
        Jdbc.RowExtractor extractor = (rs, output) -> {
            output[0] = rs.getObject(1);
            output[1] = rs.getObject(2);
            output[2] = rs.getObject(3);
        };
        when(mockResultSet.getObject(1)).thenReturn(20);
        when(mockResultSet.getObject(2)).thenReturn("Frank");
        when(mockResultSet.getObject(3)).thenReturn(null);

        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor, (key, value) -> value != null, IntFunctions.ofLinkedHashMap());

        List<String> columnLabels = Arrays.asList("id", "name", "age");
        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.size());
        assertEquals(20, result.get("id"));
        assertEquals("Frank", result.get("name"));
        assertFalse(result.containsKey("age"));
    }

    @Test
    public void testBiRowMapperToMap_WithRowExtractorAndNameConverter() throws SQLException {
        Jdbc.RowExtractor extractor = (rs, output) -> {
            output[0] = rs.getObject(1);
            output[1] = rs.getObject(2);
        };
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("first_name");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("user_age");
        when(mockResultSet.getObject(1)).thenReturn("Grace");
        when(mockResultSet.getObject(2)).thenReturn(28);

        Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor, col -> col.toUpperCase(), IntFunctions.ofTreeMap());

        List<String> columnLabels = Arrays.asList("first_name", "user_age");
        Map<String, Object> result = mapper.apply(mockResultSet, columnLabels);
        assertEquals(2, result.size());
        assertTrue(result instanceof TreeMap);
        assertEquals("Grace", result.get("FIRST_NAME"));
        assertEquals(28, result.get("USER_AGE"));
    }

    @Test
    public void testBiRowMapperToMapRetriesFailedNameConversion() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("Alice");
        when(mockResultSet.getObject(2)).thenReturn(42);
        for (final boolean useRowExtractor : new boolean[] { false, true }) {
            final java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
            final IllegalStateException failure = new IllegalStateException("name conversion failed");
            final java.util.function.Function<String, String> converter = label -> {
                if (label.equals("age") && fail.getAndSet(false)) {
                    throw failure;
                }
                return label.toUpperCase(Locale.ROOT);
            };
            final Jdbc.RowExtractor extractor = (rs, output) -> {
                output[0] = rs.getObject(1);
                output[1] = rs.getObject(2);
            };
            final Jdbc.BiRowMapper<Map<String, Object>> mapper = useRowExtractor ? Jdbc.BiRowMapper.toMap(extractor, converter, IntFunctions.ofMap())
                    : Jdbc.BiRowMapper.toMap(converter);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(mockResultSet, List.of("name", "age"))));
            assertEquals(Map.of("NAME", "Alice", "AGE", 42), mapper.apply(mockResultSet, List.of("name", "age")));
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBiRowMapper_ToRowMapper() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Bob");
        when(mockResultSet.getObject(3)).thenReturn(25);

        Jdbc.RowMapper<Object[]> rowMapper = Jdbc.BiRowMapper.TO_ARRAY.toRowMapper();
        assertNotNull(rowMapper);

        Object[] result = rowMapper.apply(mockResultSet);
        assertNotNull(result);
        assertEquals(3, result.length);
        assertEquals(1L, result[0]);
        assertEquals("Bob", result[1]);
    }

    public record NameRecord(String firstName, String lastName) {
    }

    public static class NestedEntity {
        private TestEntity user;

        public TestEntity getUser() {
            return user;
        }

        public void setUser(final TestEntity user) {
            this.user = user;
        }
    }

    // Entity with a @Column-aliased field so a ResultSet column name ("user_name") differs from the
    // Java field ("userName"), exercising the column2FieldNameMap resolution branches in the
    // entity-aware mappers (Jdbc L2037-2044 etc.).
    public static class MappedColumnEntity {
        private Long id;
        @com.landawn.abacus.annotation.Column("user_name")
        private String userName;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getUserName() {
            return userName;
        }

        public void setUserName(final String userName) {
            this.userName = userName;
        }
    }

    public static class LocaleMappedEntity {
        @com.landawn.abacus.annotation.Column("user_id")
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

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

    public static class NoIdAccount {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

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

    public static class NoIdAccountHolder {
        private NoIdAccount accounts;

        public NoIdAccount getAccounts() {
            return accounts;
        }

        public void setAccounts(final NoIdAccount accounts) {
            this.accounts = accounts;
        }
    }

    public static class BuilderNullLabelItem {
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

    public record ExtraAccessorPerson(Long id, String firstName) {
        public String getFullName() {
            return firstName + "!";
        }

        public boolean isActive() {
            return true;
        }

        public String display() {
            return firstName;
        }
    }

    @Table("rec_person")
    public static class ExtraAccessorPersonRow {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    static final Map<String, Object> EXTRA_ACCESSOR_CACHE_SOURCE = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public interface ExtraAccessorPersonCacheDao extends UncheckedNonUpdateCrudDao<ExtraAccessorPersonRow, Long, ExtraAccessorPersonCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ExtraAccessorPerson getCachedPerson(final String key) {
            return (ExtraAccessorPerson) EXTRA_ACCESSOR_CACHE_SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ExtraAccessorPerson> getCachedPersons(final String key) {
            return (List<ExtraAccessorPerson>) EXTRA_ACCESSOR_CACHE_SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getCachedObject(final String key) {
            return EXTRA_ACCESSOR_CACHE_SOURCE.get(key);
        }
    }

    public static class NsEmp {
        private Long id;
        private String name;

        public NsEmp() {
        }

        NsEmp(final Long id, final String name) {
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

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof NsEmp && Objects.equals(id, ((NsEmp) obj).id) && Objects.equals(name, ((NsEmp) obj).name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, name);
        }

        @Override
        public String toString() {
            return "NsEmp{" + id + ", " + name + "}";
        }
    }

    public static class NsDept {
        @Id
        private Long id;
        private Set<NsEmp> emps;
        private LinkedHashSet<NsEmp> orderedEmps;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Set<NsEmp> getEmps() {
            return emps;
        }

        public void setEmps(final Set<NsEmp> emps) {
            this.emps = emps;
        }

        public LinkedHashSet<NsEmp> getOrderedEmps() {
            return orderedEmps;
        }

        public void setOrderedEmps(final LinkedHashSet<NsEmp> orderedEmps) {
            this.orderedEmps = orderedEmps;
        }
    }

    public record BinaryValue(byte[] bytes) {
    }

    public record LobStreams(PushbackInputStream binary, DataInputStream data, FilterInputStream input, PushbackReader text, FilterReader reader) {
    }

    public record FileContent(FileReader file) {
    }

    public static final class RejectingStreamBean {
        public DataInputStream getData() {
            return null;
        }

        public void setData(final DataInputStream data) {
            throw new IllegalArgumentException("the setter rejected the stream");
        }
    }

    public static class StatefulPerson {
        private Long id;
        private String name;
        private Integer age;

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

        public Integer getAge() {
            return age;
        }

        public void setAge(final Integer age) {
            this.age = age;
        }
    }

    public record StatefulPersonRecord(Long id, String name, int age) {
    }

    public record StatefulPrimitiveRecord(long id, String name, long age) {
    }

    public static class ScratchPayloadRow {
        private Object first;
        private Object second;

        public Object getFirst() {
            return first;
        }

        public void setFirst(final Object first) {
            this.first = first;
        }

        public Object getSecond() {
            return second;
        }

        public void setSecond(final Object second) {
            this.second = second;
        }
    }

    public record SnapshotPayload(Object value) {
    }

    public static class SnapshotEnvelope {
        public Object key;
        public SnapshotBody payload;
    }

    public static class SnapshotBody {
        public Object value;
    }

    public static class NestedCallbackRow {
        private String first;
        private String second;

        public String getFirst() {
            return first;
        }

        public void setFirst(final String first) {
            this.first = first;
        }

        public String getSecond() {
            return second;
        }

        public void setSecond(final String second) {
            this.second = second;
        }
    }

    // Core label, prefix, layout, and disposable buffer edge cases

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

        final List<?> row = mapper.apply(mockResultSet, List.of("Id"));
        assertEquals(List.of("second"), row);
    }

    @Test
    void biRowMappersAndConsumersDetectChangedLabelsOnSameResultSetObject() throws SQLException {
        final List<String> firstLabels = List.of("id");
        final List<String> secondLabels = List.of("name", "id");

        final ResultSet rsArr = mock(ResultSet.class);
        when(rsArr.getObject(1)).thenReturn(1L, "n2");
        when(rsArr.getObject(2)).thenReturn(2L);
        final BiRowMapper<Object[]> arrMapper = BiRowMapper.to(Object[].class, l -> true, l -> l);
        assertArrayEquals(new Object[] { 1L }, arrMapper.apply(rsArr, firstLabels));
        assertArrayEquals(new Object[] { "n2", 2L }, arrMapper.apply(rsArr, secondLabels));

        final ResultSet rsList = mock(ResultSet.class);
        when(rsList.getObject(1)).thenReturn(1L, "n2");
        when(rsList.getObject(2)).thenReturn(2L);
        @SuppressWarnings("rawtypes")
        final BiRowMapper<List> listMapper = BiRowMapper.to(List.class, l -> true, l -> l);
        assertEquals(List.of(1L), listMapper.apply(rsList, firstLabels));
        assertEquals(List.of("n2", 2L), listMapper.apply(rsList, secondLabels));

        final ResultSet rsMap = mock(ResultSet.class);
        when(rsMap.getObject(1)).thenReturn(1L, 10L);
        when(rsMap.getObject(2)).thenReturn("n2");
        final List<String> mutableLabels = new ArrayList<>(List.of("id"));
        @SuppressWarnings("rawtypes")
        final BiRowMapper<LinkedHashMap> mapMapper = BiRowMapper.to(LinkedHashMap.class);
        assertEquals(Map.of("id", 1L), mapMapper.apply(rsMap, mutableLabels));
        mutableLabels.add("name");
        assertEquals(Map.of("id", 10L, "name", "n2"), mapMapper.apply(rsMap, mutableLabels));

        final ResultSet rsToMap = mock(ResultSet.class);
        when(rsToMap.getObject(1)).thenReturn(1L, "n2");
        when(rsToMap.getObject(2)).thenReturn(2L);
        final BiRowMapper<Map<String, Object>> upperMapMapper = BiRowMapper.toMap(l -> l.toUpperCase(Locale.ROOT), IntFunctions.ofLinkedHashMap());
        assertEquals(Map.of("ID", 1L), upperMapMapper.apply(rsToMap, firstLabels));
        assertEquals(Map.of("NAME", "n2", "ID", 2L), upperMapMapper.apply(rsToMap, secondLabels));

        final ResultSet rsBean = mock(ResultSet.class);
        when(rsBean.getObject(1)).thenReturn(1L, "alice");
        when(rsBean.getString(1)).thenReturn("alice");
        when(rsBean.getObject(2)).thenReturn(2L);
        final BiRowMapper<TestEntity> beanMapper = BiRowMapper.to(TestEntity.class);
        final TestEntity firstBean = beanMapper.apply(rsBean, firstLabels);
        assertEquals(1L, firstBean.getId());
        assertNull(firstBean.getName());
        final TestEntity secondBean = beanMapper.apply(rsBean, secondLabels);
        assertEquals(2L, secondBean.getId());
        assertEquals("alice", secondBean.getName());

        final ResultSet rsDisposable = mock(ResultSet.class);
        when(rsDisposable.getObject(1)).thenReturn(1L, "n2", 10L, "n3");
        when(rsDisposable.getObject(2)).thenReturn(2L, 30L);

        final BiRowMapper<DisposableObjArray> disposableMapper = BiRowMapper.toDisposableObjArray();
        assertArrayEquals(new Object[] { 1L }, disposableMapper.apply(rsDisposable, firstLabels).copy());
        assertArrayEquals(new Object[] { "n2", 2L }, disposableMapper.apply(rsDisposable, secondLabels).copy());

        final List<Object[]> consumed = new ArrayList<>();
        final BiRowConsumer disposableConsumer = BiRowConsumer.forDisposableObjArray((labels, arr) -> consumed.add(arr.copy()));
        disposableConsumer.accept(rsDisposable, firstLabels);
        disposableConsumer.accept(rsDisposable, secondLabels);
        assertArrayEquals(new Object[] { 10L }, consumed.get(0));
        assertArrayEquals(new Object[] { "n3", 30L }, consumed.get(1));

        final ResultSet rsTypedDisposable = mock(ResultSet.class);
        when(rsTypedDisposable.getObject(1)).thenReturn("7", "8");
        when(rsTypedDisposable.getString(1)).thenReturn("bob", "carol");
        when(rsTypedDisposable.getObject(2)).thenReturn("9", "11");
        final BiRowMapper<DisposableObjArray> typedDisposableMapper = BiRowMapper.toDisposableObjArray(TestEntity.class);
        assertArrayEquals(new Object[] { 7L }, typedDisposableMapper.apply(rsTypedDisposable, firstLabels).copy());
        assertArrayEquals(new Object[] { "bob", 9L }, typedDisposableMapper.apply(rsTypedDisposable, secondLabels).copy());

        final List<Object[]> typedConsumed = new ArrayList<>();
        final BiRowConsumer typedDisposableConsumer = BiRowConsumer.forDisposableObjArray(TestEntity.class, (labels, arr) -> typedConsumed.add(arr.copy()));
        typedDisposableConsumer.accept(rsTypedDisposable, firstLabels);
        typedDisposableConsumer.accept(rsTypedDisposable, secondLabels);
        assertArrayEquals(new Object[] { 8L }, typedConsumed.get(0));
        assertArrayEquals(new Object[] { "carol", 11L }, typedConsumed.get(1));

        final ResultSet rsBuilder = mock(ResultSet.class);
        when(rsBuilder.getObject(1)).thenReturn(1L, "bob");
        when(rsBuilder.getObject(2)).thenReturn(2L);
        @SuppressWarnings("rawtypes")
        final BiRowMapper<LinkedHashMap> builderMapper = BiRowMapper.builder().to(LinkedHashMap.class);
        assertEquals(Map.of("id", 1L), builderMapper.apply(rsBuilder, firstLabels));
        assertEquals(Map.of("name", "bob", "id", 2L), builderMapper.apply(rsBuilder, secondLabels));
    }

    @Test
    void biRowMapperNullLabelIncludedWithoutCustomConverterAndExcludedWhenCustomConverterReturnsNull() throws SQLException {
        final List<String> labels = Arrays.asList(null, "name");

        for (final Function<String, String> noOpConverter : Arrays.<Function<String, String>> asList(null, Fn.identity())) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn("first");
            when(rs.getObject(2)).thenReturn("second");

            final Object[] arrayRow = BiRowMapper.to(Object[].class, label -> true, noOpConverter).apply(rs, labels);
            assertArrayEquals(new Object[] { "first", "second" }, arrayRow);

            @SuppressWarnings("rawtypes")
            final List listRow = BiRowMapper.to(List.class, label -> true, noOpConverter).apply(rs, labels);
            assertEquals(List.of("first", "second"), listRow);

            @SuppressWarnings("rawtypes")
            final LinkedHashMap mapRow = BiRowMapper.to(LinkedHashMap.class, label -> true, noOpConverter).apply(rs, labels);
            assertEquals(2, mapRow.size());
            assertTrue(mapRow.containsKey(null));
            assertEquals("first", mapRow.get(null));
            assertEquals("second", mapRow.get("name"));
        }

        final ResultSet rsCustom = mock(ResultSet.class);
        when(rsCustom.getObject(1)).thenReturn("first");
        when(rsCustom.getObject(2)).thenReturn("second");

        final Function<String, String> dropNullConverter = label -> label == null ? null : label.toUpperCase(Locale.ROOT);
        assertArrayEquals(new Object[] { null, "second" }, BiRowMapper.to(Object[].class, label -> true, dropNullConverter).apply(rsCustom, labels));
        assertEquals(List.of("second"), BiRowMapper.to(List.class, label -> true, dropNullConverter).apply(rsCustom, labels));
        assertEquals(Map.of("NAME", "second"), BiRowMapper.to(LinkedHashMap.class, label -> true, dropNullConverter).apply(rsCustom, labels));

        final Function<String, String> renameNullConverter = label -> label == null ? "unnamed" : label;
        final Map<String, Object> expectedRenamed = new LinkedHashMap<>();
        expectedRenamed.put("unnamed", "first");
        expectedRenamed.put("name", "second");
        assertEquals(expectedRenamed, BiRowMapper.to(LinkedHashMap.class, label -> true, renameNullConverter).apply(rsCustom, labels));
    }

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

    @Test
    public void testConvertingBeanBiRowMapperResolvesPluralPrefixAgainstConvertedLabels() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("checking");
        when(rs.getObject(1)).thenReturn("checking");
        when(rs.getString(2)).thenReturn("savings");
        when(rs.getObject(2)).thenReturn("savings");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "ACCTS_NAME".equals(label) ? "accounts.name" : label, false)
                        .apply(rs, List.of("ACCTS_NAME", "account.name")));
        assertTrue(failure.getMessage().contains("mapping to column: account.name"), failure.getMessage());

        final List<String> labels = List.of("accounts.name", "account.name");
        final NoIdAccountHolder renamed = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "accounts.name".equals(label) ? "unmatched" : label, true)
                .apply(rs, labels);
        assertNotNull(renamed.getAccounts());
        assertEquals("savings", renamed.getAccounts().getName());

        final NoIdAccountHolder excluded = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "accounts.name".equals(label) ? null : label, false)
                .apply(rs, labels);
        assertNotNull(excluded.getAccounts());
        assertEquals("savings", excluded.getAccounts().getName());
    }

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

        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class, s -> true, s -> s, false).apply(rs, labels));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class, s -> true, s -> s).apply(rs, labels));

        final List<String> tested = new ArrayList<>();
        final TestEntity filtered = Jdbc.BiRowMapper.to(TestEntity.class, s -> {
            tested.add(s);
            return s != null;
        }, s -> s, false).apply(rs, labels);
        assertEquals(Long.valueOf(7L), filtered.getId());
        assertEquals(Arrays.asList("id", null), tested);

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

    @Test
    void resultSetLayoutBindIfSameLayoutClearsBoundRsOnReentrantMismatch() throws Exception {
        final Class<?> layoutClass = Class.forName("com.landawn.abacus.jdbc.Jdbc$ResultSetLayout");
        final Constructor<?> ctor = layoutClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        final Object layout = ctor.newInstance();

        final Method bind = layoutClass.getDeclaredMethod("bind", ResultSet.class, List.class);
        bind.setAccessible(true);
        final Method bindIfSame = layoutClass.getDeclaredMethod("bindIfSameLayout", ResultSet.class, List.class);
        bindIfSame.setAccessible(true);
        final Method isBoundTo = layoutClass.getDeclaredMethod("isBoundTo", ResultSet.class);
        isBoundTo.setAccessible(true);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSet rs3 = mock(ResultSet.class);
        bind.invoke(layout, rs1, List.of("a"));

        final List<String> reentrantLabels = new AbstractList<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public String get(final int index) {
                try {
                    bind.invoke(layout, rs3, List.of("b"));
                } catch (final Exception e) {
                    throw new AssertionError(e);
                }
                return "a";
            }
        };

        assertFalse((Boolean) bindIfSame.invoke(layout, rs2, reentrantLabels));
        assertFalse((Boolean) isBoundTo.invoke(layout, rs3));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rowMapperBuilderMapReaderSnapshotsGettersBeforeMapSupplier() throws SQLException {
        final ResultSetMetaData mdOuter = mock(ResultSetMetaData.class);
        when(mdOuter.getColumnCount()).thenReturn(3);
        when(mdOuter.getColumnLabel(1)).thenReturn("c1");
        when(mdOuter.getColumnLabel(2)).thenReturn("c2");
        when(mdOuter.getColumnLabel(3)).thenReturn("c3");
        final ResultSet outer = mock(ResultSet.class);
        when(outer.getMetaData()).thenReturn(mdOuter);
        when(outer.getObject(1)).thenReturn("v1");
        when(outer.getObject(2)).thenReturn("v2");
        when(outer.getObject(3)).thenReturn("v3");

        final ResultSetMetaData mdInner = mock(ResultSetMetaData.class);
        when(mdInner.getColumnCount()).thenReturn(1);
        when(mdInner.getColumnLabel(1)).thenReturn("k");
        final ResultSet inner = mock(ResultSet.class);
        when(inner.getMetaData()).thenReturn(mdInner);
        when(inner.getObject(1)).thenReturn("iv");

        final AtomicBoolean reentered = new AtomicBoolean();
        final RowMapper<Map<String, Object>>[] holder = new RowMapper[1];
        holder[0] = RowMapper.builder().toMap(size -> {
            if (reentered.compareAndSet(false, true)) {
                try {
                    assertEquals(Map.of("k", "iv"), holder[0].apply(inner));
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            }
            return new HashMap<>(size);
        });

        assertEquals(Map.of("c1", "v1", "c2", "v2", "c3", "v3"), holder[0].apply(outer));
    }

    // BiRowMapperBuilder label case, null label, and Unicode case tests

    @Nested
    class BiRowMapperBuilderLabelTests {
        private static final String CAPITAL_SIGMA = "Σ";
        private static final String SMALL_SIGMA = "σ";
        private static final String FINAL_SIGMA = "ς";
        private static final String UPPER_WORD = "ΟΔΟΣ";
        private static final String LOWER_WORD_FINAL_SIGMA = "οδος";
        private static final String LOWER_WORD_SMALL_SIGMA = "οδοσ";
        private static final List<String> NULL_AND_ID_LABELS = Arrays.asList(null, "id");

        private ResultSet rs;

        @BeforeEach
        void setUpResultSet() throws SQLException {
            rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn("raw");
            when(rs.getLong(2)).thenReturn(5L);
            when(rs.getObject(2)).thenReturn(5L);
        }

        private static Jdbc.ColumnGetter<String> tag(final String tag) {
            return (resultSet, columnIndex) -> tag + columnIndex;
        }

        @SuppressWarnings("rawtypes")
        private static List<?> map(final Jdbc.BiRowMapper.BiRowMapperBuilder builder, final ResultSet rs, final List<String> labels) throws SQLException {
            final Jdbc.BiRowMapper<List> mapper = builder.to(List.class);
            return mapper.apply(rs, labels);
        }

        @Test
        void labelsDifferingOnlyInCaseEachUseTheirOwnGetter() throws SQLException {
            assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id", "ID")));
            assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("id", "ID")));
            assertEquals(List.of("B1", "A2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("ID", "id")));

            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id")));
            assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("ID")));

            assertEquals(List.of("A1", "B2"),
                    map(Jdbc.BiRowMapper.builder().get("id", tag("A")).getObject("ID", String.class).get("ID", tag("B")), rs, List.of("id", "ID")));
        }

        @Test
        void labelMatchingNoNameExactlyUsesTheLastConfiguredCaseInsensitiveMatch() throws SQLException {
            assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("Id")));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("Id")));
            assertEquals(List.of("C1", "x2"),
                    map(Jdbc.BiRowMapper.builder(tag("x")).get("iD", tag("A")).get("ID", tag("B")).get("id", tag("C")), rs, List.of("Id", "other")));
        }

        @Test
        void reconfiguringANameReplacesItsGetterAndMakesItTheLastConfigured() throws SQLException {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")).get("id", tag("C"));

            assertEquals(List.of("C1", "B2"), map(builder, rs, List.of("id", "ID")));
            assertEquals(List.of("C1"), map(builder, rs, List.of("Id")));

            builder.get("ID", tag("D"));
            assertEquals(List.of("D1"), map(builder, rs, List.of("Id")));
            assertEquals(List.of("C1", "D2"), map(builder, rs, List.of("id", "ID")));
        }

        @Test
        void configuredNamesMatchingNoLabelEvenIgnoringCaseAreStillRejected() {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B"));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("name")));
            assertTrue(failure.getMessage().contains("[id, ID]"), failure.getMessage());
        }

        private static Map<String, Object> mapWithNullKey() {
            final Map<String, Object> expected = new HashMap<>();
            expected.put(null, "raw");
            expected.put("id", 5L);
            return expected;
        }

        private static Object itemView(final Object item) {
            return Arrays.asList(((BuilderNullLabelItem) item).getId(), ((BuilderNullLabelItem) item).getName());
        }

        static Stream<Arguments> buildersWithNullLabel() {
            final Function<Object, Object> same = row -> row;
            final Function<Object, Object> arrayAsList = row -> Arrays.asList((Object[]) row);
            final Function<Object, Object> itemView = BiRowMapperBuilderLabelTests::itemView;

            return Stream.of(Arguments.of("to(Map)", BiRowMapper.builder().to(Map.class), same, mapWithNullKey()),
                    Arguments.of("to(LinkedHashMap, true)", BiRowMapper.builder().to(LinkedHashMap.class, true), same, mapWithNullKey()),
                    Arguments.of("to(List)", BiRowMapper.builder().to(List.class), same, Arrays.asList("raw", 5L)),
                    Arguments.of("to(Object[])", BiRowMapper.builder().to(Object[].class), arrayAsList, Arrays.asList("raw", 5L)),
                    Arguments.of("to(bean, true)", BiRowMapper.builder().to(BuilderNullLabelItem.class, true), itemView, Arrays.asList(5L, null)),
                    Arguments.of("builder().getLong(\"id\").to(bean, true)", BiRowMapper.builder().getLong("id").to(BuilderNullLabelItem.class, true), itemView,
                            Arrays.asList(5L, null)),
                    Arguments.of("to(bean)", BiRowMapper.builder().to(BuilderNullLabelItem.class), same,
                            new IllegalArgumentException(
                                    "No property in class: " + ClassUtil.getCanonicalClassName(BuilderNullLabelItem.class) + " mapping to column: null")),
                    Arguments.of("to(bean, false)", BiRowMapper.builder().to(BuilderNullLabelItem.class, false), same, new IllegalArgumentException(
                            "No property in class: " + ClassUtil.getCanonicalClassName(BuilderNullLabelItem.class) + " mapping to column: null")));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("buildersWithNullLabel")
        void nullLabel(final String name, final BiRowMapper<?> mapper, final Function<Object, Object> view, final Object expected) throws SQLException {
            if (expected instanceof final IllegalArgumentException expectedFailure) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs, NULL_AND_ID_LABELS), name);
                assertEquals(expectedFailure.getMessage(), failure.getMessage(), name);
                assertEquals(expectedFailure.getMessage(),
                        assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs, NULL_AND_ID_LABELS), name).getMessage(), name);
                return;
            }

            assertEquals(expected, view.apply(mapper.apply(rs, NULL_AND_ID_LABELS)), name);
            assertEquals(expected, view.apply(mapper.apply(rs, NULL_AND_ID_LABELS)), name);
        }

        @Test
        void unicodeSigmaFormsAreEqualIgnoringCaseButNotWhenLowerCased() {
            assertTrue(CAPITAL_SIGMA.equalsIgnoreCase(FINAL_SIGMA));
            assertFalse(CAPITAL_SIGMA.toLowerCase(Locale.ROOT).equals(FINAL_SIGMA.toLowerCase(Locale.ROOT)));
            assertTrue(UPPER_WORD.equalsIgnoreCase(LOWER_WORD_SMALL_SIGMA));
            assertFalse(UPPER_WORD.toLowerCase(Locale.ROOT).equals(LOWER_WORD_SMALL_SIGMA));
        }

        @Test
        void capitalSigmaAndFinalSigmaMatchEachOther() throws SQLException {
            assertEquals(List.of("A1", "x2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(CAPITAL_SIGMA, tag("A")), rs, List.of(FINAL_SIGMA, "other")));
            assertEquals(List.of("A1", "x2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(FINAL_SIGMA, tag("A")), rs, List.of(CAPITAL_SIGMA, "other")));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(SMALL_SIGMA, tag("A")), rs, List.of(FINAL_SIGMA)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(FINAL_SIGMA, tag("A")), rs, List.of(SMALL_SIGMA)));
        }

        @Test
        void wordEndingInSigmaMatchesInEitherCaseAndWithEitherLowerCaseSigma() throws SQLException {
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(UPPER_WORD, tag("A")), rs, List.of(LOWER_WORD_SMALL_SIGMA)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_SMALL_SIGMA, tag("A")), rs, List.of(UPPER_WORD)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_SMALL_SIGMA, tag("A")), rs, List.of(LOWER_WORD_FINAL_SIGMA)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(UPPER_WORD, tag("A")), rs, List.of(LOWER_WORD_FINAL_SIGMA)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_FINAL_SIGMA, tag("A")), rs, List.of(UPPER_WORD)));
        }

        @Test
        void exactMatchIsPreferredAmongTheSigmaForms() throws SQLException {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")).get(FINAL_SIGMA, tag("B"));

            assertEquals(List.of("A1", "B2"), map(builder, rs, List.of(CAPITAL_SIGMA, FINAL_SIGMA)));
            assertEquals(List.of("B1", "A2"), map(builder, rs, List.of(FINAL_SIGMA, CAPITAL_SIGMA)));
            assertEquals(List.of("A1"), map(builder, rs, List.of(CAPITAL_SIGMA)));
            assertEquals(List.of("B1"), map(builder, rs, List.of(FINAL_SIGMA)));
        }

        @Test
        void lastConfiguredWinsAmongTheSigmaFormsForALabelMatchingNoneExactly() throws SQLException {
            assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")).get(FINAL_SIGMA, tag("B")), rs, List.of(SMALL_SIGMA)));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(FINAL_SIGMA, tag("B")).get(CAPITAL_SIGMA, tag("A")), rs, List.of(SMALL_SIGMA)));

            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder()
                    .get(CAPITAL_SIGMA, tag("A"))
                    .get(FINAL_SIGMA, tag("B"))
                    .get(CAPITAL_SIGMA, tag("C"));
            assertEquals(List.of("C1"), map(builder, rs, List.of(SMALL_SIGMA)));
            assertEquals(List.of("C1", "B2"), map(builder, rs, List.of(CAPITAL_SIGMA, FINAL_SIGMA)));
        }

        @Test
        void asciiCaseInsensitiveMatchingIsUnchanged() throws SQLException {
            assertEquals(List.of("A1", "B2", "x3"),
                    map(Jdbc.BiRowMapper.builder(tag("x")).get("user_id", tag("A")).get("NAME", tag("B")), rs, List.of("USER_ID", "name", "other")));
            assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("Id")));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("Id")));
            assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id", "ID")));
            assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id")));
        }

        @Test
        void namesNotEqualIgnoringCaseDoNotMatch() {
            final IllegalArgumentException sharpS = assertThrows(IllegalArgumentException.class,
                    () -> map(Jdbc.BiRowMapper.builder().get("straße", tag("A")), rs, List.of("STRASSE")));
            assertEquals("ColumnGetters for [straße] are not found in ResultSet columns: [STRASSE]", sharpS.getMessage());

            final IllegalArgumentException other = assertThrows(IllegalArgumentException.class,
                    () -> map(Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")), rs, List.of("Τ")));
            assertEquals("ColumnGetters for [" + CAPITAL_SIGMA + "] are not found in ResultSet columns: [Τ]", other.getMessage());
        }

        @Test
        void unmatchedNamesAreReportedInConfigurationOrder() {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder()
                    .get("zeta", tag("A"))
                    .get(CAPITAL_SIGMA, tag("B"))
                    .get("Alpha", tag("C"))
                    .get("ID", tag("D"));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("id", "name")));
            assertEquals("ColumnGetters for [zeta, " + CAPITAL_SIGMA + ", Alpha] are not found in ResultSet columns: [id, name]", failure.getMessage());
        }

        @Test
        void nullLabelUsesTheDefaultGetter() throws SQLException {
            assertEquals(List.of("x1", "A2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(CAPITAL_SIGMA, tag("A")), rs, Arrays.asList(null, FINAL_SIGMA)));
        }

        @Test
        void withoutConfiguredGettersEveryColumnUsesTheDefaultGetter() throws SQLException {
            assertEquals(List.of("x1", "x2", "x3", "x4"), map(Jdbc.BiRowMapper.builder(tag("x")), rs, Arrays.asList("id", "ID", null, FINAL_SIGMA)));
            assertEquals(List.of(), map(Jdbc.BiRowMapper.builder(tag("x")), rs, List.of()));
        }

        @Test
        void caseEqualConfiguredNamesAreMatchedOrReportedTogether() throws SQLException {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder(tag("x"))
                    .get("id", tag("A"))
                    .get("ID", tag("B"))
                    .get("name", tag("C"));

            assertEquals(List.of("B1", "C2"), map(builder, rs, List.of("Id", "NAME")));

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("NAME", "other")));
            assertTrue(ex.getMessage().startsWith("ColumnGetters for [id, ID] are not found in ResultSet columns: "), ex.getMessage());
        }
    }

    // Record extra accessor mapping tests

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class RecordExtraAccessorMappingTests {
        private static final String SELECT_COMPONENTS = "SELECT id, first_name FROM rec_person ORDER BY id";
        private static final String SELECT_WITH_ACCESSOR_COLUMNS = "SELECT id, first_name, 'zz' AS full_name, FALSE AS active FROM rec_person ORDER BY id";
        private static final List<ExtraAccessorPerson> PERSONS = Arrays.asList(new ExtraAccessorPerson(1L, "a"), new ExtraAccessorPerson(2L, null));

        private JdbcDataSource ds;

        @BeforeAll
        void initDb() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:jdbc_record_extra_accessor_mapping;DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE rec_person (id BIGINT PRIMARY KEY, first_name VARCHAR(16))");
                st.execute("INSERT INTO rec_person VALUES (1, 'a'), (2, NULL)");
            }
        }

        @AfterAll
        void shutdownDb() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        @Test
        void listMapsRowsToTheRecord() throws SQLException {
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(ExtraAccessorPerson.class));
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, "SELECT first_name, id FROM rec_person ORDER BY id").list(ExtraAccessorPerson.class));
            assertEquals(Arrays.asList(new ExtraAccessorPerson(1L, null), new ExtraAccessorPerson(2L, null)),
                    JdbcUtil.prepareQuery(ds, "SELECT id FROM rec_person ORDER BY id").list(ExtraAccessorPerson.class));
        }

        @Test
        void findFirstAndStreamMapRowsToTheRecord() throws SQLException {
            assertEquals(new ExtraAccessorPerson(1L, "a"), JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).findFirst(ExtraAccessorPerson.class).orElseThrow());
            assertFalse(JdbcUtil.prepareQuery(ds, "SELECT id, first_name FROM rec_person WHERE id = -1").findFirst(ExtraAccessorPerson.class).isPresent());
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).stream(ExtraAccessorPerson.class).toList());
        }

        @Test
        void biRowMapperMapsRowsToTheRecord() throws SQLException {
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(Jdbc.BiRowMapper.to(ExtraAccessorPerson.class)));
            assertEquals(new ExtraAccessorPerson(1L, "a"),
                    JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).findFirst(Jdbc.BiRowMapper.to(ExtraAccessorPerson.class)).orElseThrow());
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(Jdbc.BiRowMapper.to(ExtraAccessorPerson.class, true)));
        }

        @Test
        void columnNamedAfterAnExtraAccessorIsIgnored() throws SQLException {
            final List<ExtraAccessorPerson> persons = JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).list(ExtraAccessorPerson.class);

            assertEquals(PERSONS, persons);
            assertEquals("a!", persons.get(0).getFullName());
            assertTrue(persons.get(0).isActive());

            assertEquals(new ExtraAccessorPerson(1L, "a"),
                    JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).findFirst(ExtraAccessorPerson.class).orElseThrow());
            assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).list(Jdbc.BiRowMapper.to(ExtraAccessorPerson.class)));
        }

        @Test
        void columnMatchingNeitherComponentNorAccessorIsStillRejected() {
            final String sql = "SELECT id, first_name, 'x' AS display, 'y' AS nickname FROM rec_person ORDER BY id";

            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareQuery(ds, sql).list(ExtraAccessorPerson.class));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareQuery(ds, sql).list(Jdbc.BiRowMapper.to(ExtraAccessorPerson.class)));
        }

        @Test
        void jsonDaoCacheCopiesTheRecord() {
            final ExtraAccessorPersonCacheDao dao = JdbcUtil.createDao(ExtraAccessorPersonCacheDao.class, ds);
            final ExtraAccessorPerson person = new ExtraAccessorPerson(7L, "g");
            final List<ExtraAccessorPerson> persons = new ArrayList<>(PERSONS);
            EXTRA_ACCESSOR_CACHE_SOURCE.put("person", person);
            EXTRA_ACCESSOR_CACHE_SOURCE.put("persons", persons);

            assertSame(person, dao.getCachedPerson("person"));
            assertEquals(person, dao.getCachedPerson("person"));
            assertNotSame(person, dao.getCachedPerson("person"));

            assertSame(persons, dao.getCachedPersons("persons"));
            final List<ExtraAccessorPerson> copy = dao.getCachedPersons("persons");
            assertNotSame(persons, copy);
            assertEquals(persons, copy);
            assertSame(ExtraAccessorPerson.class, copy.get(0).getClass());

            assertSame(person, dao.getCachedObject("person"));
            assertEquals(person, dao.getCachedObject("person"));
            assertNotSame(person, dao.getCachedObject("person"));
        }
    }

    // Nested Set property mapping tests

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class NestedSetPropertyMappingTests {
        private static final String JOIN_SQL = "SELECT d.id, e.id AS \"emps.id\", e.name AS \"emps.name\", e.id AS \"orderedEmps.id\","
                + " e.name AS \"orderedEmps.name\" FROM ns_dept d JOIN ns_emp e ON e.dept_id = d.id ORDER BY d.id, e.id";
        private static final String PREFIXED_JOIN_SQL = "SELECT d.id, e.id AS \"e.id\", e.name AS \"e.name\", e.id AS \"o.id\", e.name AS \"o.name\""
                + " FROM ns_dept d JOIN ns_emp e ON e.dept_id = d.id ORDER BY d.id, e.id";

        private JdbcDataSource ds;

        @BeforeAll
        void initDb() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:jdbc_nested_set_property_mapping;DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE ns_dept (id BIGINT PRIMARY KEY)");
                st.execute("CREATE TABLE ns_emp (id BIGINT PRIMARY KEY, name VARCHAR(32), dept_id BIGINT)");
                st.execute("INSERT INTO ns_dept VALUES (1), (2)");
                st.execute("INSERT INTO ns_emp VALUES (10, 'e10', 1), (11, 'e11', 1), (12, 'e12', 2)");
            }
        }

        @AfterAll
        void shutdownDb() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private static void assertSingleFindableElement(final Set<NsEmp> emps, final long id, final String name) {
            assertEquals(1, emps.size());

            final NsEmp element = emps.iterator().next();
            assertEquals(id, element.getId());
            assertEquals(name, element.getName());

            assertTrue(emps.contains(element), "contains(its own element) of " + emps);
            assertTrue(emps.contains(new NsEmp(id, name)), "contains(an equal element) of " + emps);
            assertFalse(emps.contains(new NsEmp()), "contains(an empty element) of " + emps);
            assertEquals(Set.of(new NsEmp(id, name)), emps);
            assertTrue(emps.remove(new NsEmp(id, name)));
            assertTrue(emps.isEmpty());
        }

        private static void assertRows(final List<NsDept> depts) {
            assertEquals(3, depts.size());

            final long[] deptIds = { 1L, 1L, 2L };
            final long[] empIds = { 10L, 11L, 12L };

            for (int i = 0; i < 3; i++) {
                final NsDept dept = depts.get(i);

                assertEquals(deptIds[i], dept.getId());
                assertSame(HashSet.class, dept.getEmps().getClass());
                assertSame(LinkedHashSet.class, dept.getOrderedEmps().getClass());
                assertSingleFindableElement(dept.getEmps(), empIds[i], "e" + empIds[i]);
                assertSingleFindableElement(dept.getOrderedEmps(), empIds[i], "e" + empIds[i]);
            }
        }

        @Test
        void listOfBeanClassStoresNestedSetElementUnderItsFinalHash() throws SQLException {
            assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).list(NsDept.class));
        }

        @Test
        void biRowMapperStoresNestedSetElementUnderItsFinalHash() throws SQLException {
            assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).list(Jdbc.BiRowMapper.to(NsDept.class)));
            assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).stream(Jdbc.BiRowMapper.to(NsDept.class, true)).toList());
        }

        @Test
        void prefixMappedBiRowMapperStoresNestedSetElementUnderItsFinalHash() throws SQLException {
            final Map<String, String> prefixAndPropNameMap = Map.of("e", "emps", "o", "orderedEmps");

            assertRows(JdbcUtil.prepareQuery(ds, PREFIXED_JOIN_SQL).list(Jdbc.BiRowMapper.to(NsDept.class, prefixAndPropNameMap)));
        }

        @Test
        void mergedListKeepsNestedSetElementsFindable() throws SQLException {
            final List<NsDept> depts = JdbcUtil.prepareQuery(ds, JOIN_SQL).query(Jdbc.ResultExtractor.toMergedList(NsDept.class));

            assertEquals(2, depts.size());
            assertEquals(1L, depts.get(0).getId());
            assertEquals(Set.of(new NsEmp(10L, "e10"), new NsEmp(11L, "e11")), depts.get(0).getEmps());
            assertTrue(depts.get(0).getEmps().contains(new NsEmp(11L, "e11")));
            assertTrue(depts.get(0).getOrderedEmps().contains(new NsEmp(10L, "e10")));
            assertEquals(2L, depts.get(1).getId());
            assertEquals(Set.of(new NsEmp(12L, "e12")), depts.get(1).getEmps());
        }
    }

    // Bean LOB stream adaptation tests

    @Nested
    class BeanLobStreamTests {
        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void materializedBytesOutliveTheLocatorAndRespectTheGetterOwnership(final boolean owned) throws SQLException {
            final Blob blob = mock(Blob.class);
            final byte[] bytes = { 0, 1, -1 };
            when(blob.length()).thenReturn(3L);
            when(blob.getBytes(1, 3)).thenReturn(bytes);
            final Jdbc.ColumnGetter<Blob> getter = (rs, index) -> blob;
            final var mapper = Jdbc.BiRowMapper.builder().get("bytes", owned ? Jdbc.ColumnGetter.owned(getter) : getter).to(BinaryValue.class);

            final BinaryValue row = mapper.apply(mock(ResultSet.class), List.of("bytes"));
            verify(blob, owned ? times(1) : never()).free();
            assertArrayEquals(bytes, row.bytes());
        }

        @Test
        void adaptedStreamsKeepLocatorsOpenUntilTheCallerClosesThem() throws Exception {
            final ResultSet rows = mock(ResultSet.class);
            final List<String> labels = List.of("binary", "data", "input", "text", "reader");
            final var builder = Jdbc.BiRowMapper.builder();
            final List<Blob> blobs = List.of(mock(Blob.class), mock(Blob.class), mock(Blob.class));
            final List<Clob> clobs = List.of(mock(Clob.class), mock(Clob.class));
            for (int i = 0; i < blobs.size(); i++) {
                when(rows.getBlob(i + 1)).thenReturn(blobs.get(i));
                when(blobs.get(i).getBinaryStream()).thenReturn(new ByteArrayInputStream(new byte[] { 1, 2 }));
                builder.get(labels.get(i), Jdbc.ColumnGetter.GET_BLOB);
            }
            for (int i = 0; i < clobs.size(); i++) {
                final int column = blobs.size() + i;
                when(rows.getClob(column + 1)).thenReturn(clobs.get(i));
                when(clobs.get(i).getCharacterStream()).thenReturn(new StringReader("ab"));
                builder.get(labels.get(column), Jdbc.ColumnGetter.GET_CLOB);
            }

            final LobStreams row = builder.to(LobStreams.class).apply(rows, labels);
            try (var binary = row.binary();
                 var data = row.data();
                 var input = row.input();
                 var text = row.text();
                 var reader = row.reader()) {
                binary.unread(7);
                assertEquals(7, binary.read());
                assertEquals(1, binary.read());
                assertEquals(0x0102, data.readUnsignedShort());
                assertEquals(1, input.read());
                text.unread('z');
                assertEquals('z', text.read());
                assertEquals('a', text.read());
                assertEquals('a', reader.read());
                for (final Blob blob : blobs) {
                    verify(blob, never()).free();
                }
                for (final Clob clob : clobs) {
                    verify(clob, never()).free();
                }
            }
            for (final Blob blob : blobs) {
                verify(blob).free();
            }
            for (final Clob clob : clobs) {
                verify(clob).free();
            }
        }

        @Test
        void failedPropertyAssignmentClosesTheUndeliveredStream() throws SQLException {
            final ResultSet rows = mock(ResultSet.class);
            final Blob blob = mock(Blob.class);
            when(rows.getBlob(1)).thenReturn(blob);
            when(blob.getBinaryStream()).thenReturn(new ByteArrayInputStream(new byte[] { 7 }));
            final var mapper = Jdbc.BiRowMapper.builder().get("data", Jdbc.ColumnGetter.GET_BLOB).to(RejectingStreamBean.class);

            Throwable failure = assertThrows(RuntimeException.class, () -> mapper.apply(rows, List.of("data")));
            while (failure.getCause() != null) {
                failure = failure.getCause();
            }
            assertEquals("the setter rejected the stream", failure.getMessage());
            verify(blob).free();
        }

        @Test
        void failedReaderAdaptationClosesTheOpenedReaderButLeavesABorrowedClobAlone() throws Exception {
            final Clob clob = mock(Clob.class);
            final Reader reader = mock(Reader.class);
            when(clob.getCharacterStream()).thenReturn(reader);
            final var mapper = Jdbc.BiRowMapper.builder().get("file", (rs, i) -> clob).to(FileContent.class);

            assertThrows(UnsupportedOperationException.class, () -> mapper.apply(mock(ResultSet.class), List.of("file")));
            verify(reader).close();
            verify(clob, never()).free();
        }

        @Test
        void missingLobStreamsAreNotWrappedInUnusableAdapters() throws SQLException {
            final Blob binary = mock(Blob.class);
            final Clob text = mock(Clob.class);
            final var mapper = Jdbc.BiRowMapper.builder().get("binary", (rs, i) -> binary).get("text", (rs, i) -> text).to(LobStreams.class);

            final LobStreams row = mapper.apply(mock(ResultSet.class), List.of("binary", "text"));
            assertNull(row.binary());
            assertNull(row.text());
            verify(binary).getBinaryStream();
            verify(text).getCharacterStream();
            verify(binary, never()).free();
            verify(text, never()).free();
        }
    }

    // RowMapper / BiRowMapper reuse tests

    @Nested
    class RowMapperReuseTests {
        private static final List<String> COLUMNS = List.of("id", "name");
        private static final List<String> REVERSED = List.of("name", "id");

        @ParameterizedTest(name = "{0}")
        @MethodSource("rowMappers")
        <T> void biRowMapper_reusesMatchingLayoutsAndRebindsReorderedColumns(final Jdbc.BiRowMapper<T> mapper, final BiConsumer<ExpectedRow, T> check)
                throws SQLException {
            final ExpectedRow alice = new ExpectedRow(1L, "Alice", false);
            final ExpectedRow beth = new ExpectedRow(2L, "Beth", false);
            final ExpectedRow clara = new ExpectedRow(3L, "Clara", true);
            final ResultSet first = row(COLUMNS, alice.id(), alice.name());
            final ResultSet second = row(COLUMNS, beth.id(), beth.name());
            final ResultSet third = row(REVERSED, clara.id(), clara.name());

            assertAll("initial, reused, equivalent and reordered layouts", () -> check.accept(alice, mapper.apply(first, COLUMNS)),
                    () -> check.accept(alice, mapper.apply(first, COLUMNS)), () -> check.accept(beth, mapper.apply(second, new ArrayList<>(COLUMNS))),
                    () -> check.accept(clara, mapper.apply(third, REVERSED)));
        }

        record ExpectedRow(long id, String name, boolean reversed) {
            List<Object> values() {
                return reversed ? List.of(name, id) : List.of(id, name);
            }

            void assertEntity(final TestEntity entity) {
                assertEquals(id, entity.getId());
                assertEquals(name, entity.getName());
            }
        }

        private static <T> Arguments mapping(final String name, final Jdbc.BiRowMapper<T> mapper, final BiConsumer<ExpectedRow, ? super T> check) {
            return Arguments.of(Named.of(name, mapper), check);
        }

        static Stream<Arguments> rowMappers() {
            final var extracted = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(TestEntity.class), name -> name.toUpperCase(Locale.ROOT),
                    IntFunctions.ofMap());
            final var converted = Jdbc.BiRowMapper.toMap(name -> name.toUpperCase(Locale.ROOT), IntFunctions.ofMap());
            final BiConsumer<ExpectedRow, Map<?, ?>> checkUpperCase = (row, result) -> assertEquals(Map.of("ID", row.id(), "NAME", row.name()), result);

            return Stream.of(
                    mapping("filtered array", Jdbc.BiRowMapper.to(Object[].class, "name"::equals, null, false),
                            (row, result) -> assertArrayEquals(row.reversed() ? new Object[] { row.name(), null } : new Object[] { null, row.name() }, result)),
                    mapping("filtered list", Jdbc.BiRowMapper.to(List.class, "name"::equals, null, false),
                            (row, result) -> assertEquals(List.of(row.name()), result)),
                    mapping("map", Jdbc.BiRowMapper.to(Map.class), (row, result) -> assertEquals(Map.of("id", row.id(), "name", row.name()), result)),
                    mapping("filtered map", Jdbc.BiRowMapper.to(Map.class, "name"::equals, null, false),
                            (row, result) -> assertEquals(Map.of("name", row.name()), result)),
                    mapping("converted map", converted, checkUpperCase), mapping("extracted map", extracted, checkUpperCase),
                    mapping("entity", Jdbc.BiRowMapper.to(TestEntity.class), ExpectedRow::assertEntity),
                    mapping("built entity", Jdbc.BiRowMapper.builder().getString("name").to(TestEntity.class), ExpectedRow::assertEntity),
                    mapping("built list", Jdbc.BiRowMapper.builder().getString("name").to(List.class), (row, result) -> assertEquals(row.values(), result)),
                    mapping("disposable", Jdbc.BiRowMapper.toDisposableObjArray(TestEntity.class),
                            (row, result) -> assertEquals(row.values(), List.of(result.get(0), result.get(1)))));
        }

        @Test
        void rowMapper_readsCurrentValuesWhenTheLayoutStaysTheSame() throws SQLException {
            final ResultSet rows = row(COLUMNS, 1L, "Alice");
            when(rows.getObject(2)).thenReturn("Alice", "Beth");
            final var collection = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, ArrayList::new);
            final var array = Jdbc.RowMapper.builder().toArray();
            final var list = Jdbc.RowMapper.builder().toList();

            assertEquals(List.of(1L, "Alice"), collection.apply(rows));
            assertEquals(List.of(1L, "Beth"), collection.apply(rows));
            assertArrayEquals(new Object[] { 1L, "Beth" }, array.apply(rows));
            assertEquals(List.of(1L, "Beth"), list.apply(rows));

            when(rows.getObject(2)).thenReturn("Clara");
            assertArrayEquals(new Object[] { 1L, "Clara" }, array.apply(rows));
            assertEquals(List.of(1L, "Clara"), list.apply(rows));
        }

        @Test
        void rowMapper_rebindsMetadataAndFinisherLabelsAcrossCursors() throws SQLException {
            final var map = Jdbc.RowMapper.builder().toMap();
            final Jdbc.RowMapper<String> formatted = Jdbc.RowMapper.builder().to((labels, values) -> labels.getFirst() + "=" + values.get(0));
            final Jdbc.RowMapper<DisposableObjArray> typed = Jdbc.RowMapper.toDisposableObjArray(TestEntity.class);

            for (final List<String> labels : List.of(COLUMNS, COLUMNS, REVERSED)) {
                final ResultSet rows = row(labels, 5L, "Eve");
                assertEquals(Map.of("id", 5L, "name", "Eve"), map.apply(rows));
                assertEquals(labels.equals(COLUMNS) ? "id=5" : "name=Eve", formatted.apply(rows));
                assertEquals(5L, typed.apply(rows).get(labels.indexOf("id")));
                final DisposableObjArray values = typed.apply(rows);
                assertEquals(5L, values.get(labels.indexOf("id")));
                assertEquals("Eve", values.get(labels.indexOf("name")));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void rowExtractor_rejectsShortBuffersAndCanStillReadTheNextCursor(final boolean typed) throws SQLException {
            final Jdbc.RowExtractor extractor = typed ? Jdbc.RowExtractor.forType(TestEntity.class) : Jdbc.RowExtractor.builder().build();
            final Object[] output = new Object[2];
            final ResultSet first = row(COLUMNS, 1L, "Alice");
            final ResultSet second = row(COLUMNS, 2L, "Beth");

            extractor.accept(first, output);
            assertArrayEquals(new Object[] { 1L, "Alice" }, output);
            assertThrows(IllegalArgumentException.class, () -> extractor.accept(first, new Object[1]));
            extractor.accept(second, output);
            assertArrayEquals(new Object[] { 2L, "Beth" }, output);
        }

        @Test
        void rowConsumers_readFreshValuesThroughRepeatedAndEquivalentLayouts() throws SQLException {
            final List<String> names = new ArrayList<>();
            final Jdbc.RowConsumer untyped = Jdbc.RowConsumer.forDisposableObjArray(values -> names.add((String) values.get(1)));
            final Jdbc.RowConsumer typed = Jdbc.RowConsumer.forDisposableObjArray(TestEntity.class, values -> names.add((String) values.get(1)));
            final Jdbc.BiRowConsumer labeled = Jdbc.BiRowConsumer.forDisposableObjArray(TestEntity.class,
                    (labels, values) -> names.add((String) values.get(labels.indexOf("name"))));
            final ResultSet first = row(COLUMNS, 1L, "Alice");
            final ResultSet second = row(COLUMNS, 2L, "Beth");

            for (final ResultSet cursor : List.of(first, second)) {
                untyped.accept(cursor);
                typed.accept(cursor);
                labeled.accept(cursor, new ArrayList<>(COLUMNS));
            }

            assertEquals(List.of("Alice", "Alice", "Alice", "Beth", "Beth", "Beth"), names);
        }

        @Test
        void scalarBuilder_reusesTheNamedGetterOnAnEquivalentCursor() throws SQLException {
            final Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.builder().getString("name").to(String.class);
            final List<String> labels = List.of("name");
            final ResultSet second = mock(ResultSet.class);
            when(mockResultSet.getString(1)).thenReturn("first", "next");
            when(second.getString(1)).thenReturn("last");

            assertEquals("first", mapper.apply(mockResultSet, labels));
            assertEquals("next", mapper.apply(mockResultSet, labels));
            assertEquals("last", mapper.apply(second, new ArrayList<>(labels)));
            verify(second).getString(1);
        }

        private static ResultSet row(final List<String> labels, final long id, final String name) throws SQLException {
            final ResultSet rows = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(rows.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(labels.size());
            for (int i = 0; i < labels.size(); i++) {
                when(metadata.getColumnLabel(i + 1)).thenReturn(labels.get(i));
            }
            when(rows.getObject(labels.indexOf("id") + 1)).thenReturn(id);
            when(rows.getObject(labels.indexOf("name") + 1)).thenReturn(name);
            when(rows.getString(labels.indexOf("name") + 1)).thenReturn(name);
            return rows;
        }
    }

    // Stateful mapper layout reinitialization tests (H2)

    @Nested
    class StatefulMapperReuseTests {
        private static final String NARROW = "SELECT CAST(1 AS BIGINT) AS \"id\"";
        private static final String WIDE = "SELECT CAST(2 AS BIGINT) AS \"id\", 'n2' AS \"name\", 20 AS \"age\"";
        private static final String REORDERED = "SELECT 30 AS \"age\", 'n3' AS \"name\", CAST(3 AS BIGINT) AS \"id\"";
        private static final String UNMATCHED = "SELECT CAST(4 AS BIGINT) AS \"id\", 'x' AS \"bogus\"";

        private Connection conn;

        @BeforeEach
        void openConnection() throws SQLException {
            conn = DriverManager.getConnection("jdbc:h2:mem:");
        }

        @AfterEach
        void closeConnection() throws SQLException {
            if (conn != null) {
                conn.close();
            }
        }

        @Test
        void rowMapperFactoriesReinitializeForEachResultSetLayout() throws SQLException {
            final Jdbc.RowMapper<Object[]> arrayMapper = Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT);
            final Jdbc.RowMapper<List<Object>> listMapper = Jdbc.RowMapper.toList(Jdbc.ColumnGetter.GET_OBJECT);
            final Jdbc.RowMapper<List<Object>> disposableMapper = Jdbc.RowMapper.toDisposableObjArray().andThen(DisposableObjArray::toList);
            final Jdbc.RowMapper<ArrayList<Object>> collectionMapper = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, ArrayList::new);

            for (final Jdbc.RowMapper<?> mapper : List.of(arrayMapper.andThen(Arrays::asList), listMapper, disposableMapper, collectionMapper)) {
                assertEquals(List.of(1L), map(NARROW, mapper));
                assertEquals(List.of(2L, "n2", 20), map(WIDE, mapper));
                assertEquals(List.of(30, "n3", 3L), map(REORDERED, mapper));
                assertEquals(List.of(1L), map(NARROW, mapper));
            }
        }

        @Test
        void rowMapperTypedDisposableArrayReinitializesColumnTypes() throws SQLException {
            final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.toDisposableObjArray(StatefulPerson.class).andThen(DisposableObjArray::toList);

            assertEquals(List.of(2L, "n2", 20), map(WIDE, mapper));
            final List<Object> reordered = map(REORDERED, mapper);
            assertEquals(List.of(30, "n3", 3L), reordered);
            assertEquals(Integer.class, reordered.get(0).getClass());
            assertEquals(List.of(1L), map(NARROW, mapper));
        }

        @SuppressWarnings("deprecation")
        @Test
        void biRowMapperToRowMapperReadsLabelsOfEachResultSet() throws SQLException {
            final Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.TO_LINKED_HASH_MAP.toRowMapper();

            assertEquals(List.of("id", "name", "age"), new ArrayList<>(map(WIDE, mapper).keySet()));
            assertEquals(Map.of("id", 1L), map(NARROW, mapper));
            assertEquals(List.of("age", "name", "id"), new ArrayList<>(map(REORDERED, mapper).keySet()));
        }

        @Test
        void rowMapperBuilderMappersReinitializeForEachResultSetLayout() throws SQLException {
            final Jdbc.RowMapper.RowMapperBuilder builder = Jdbc.RowMapper.builder();
            final List<Jdbc.RowMapper<?>> mappers = List.of(builder.toArray().andThen(Arrays::asList), builder.toList(),
                    builder.<ArrayList<Object>> toCollection(ArrayList::new), builder.to(DisposableObjArray::toList),
                    builder.<List<Object>> to((labels, row) -> row.toList()));

            for (final Jdbc.RowMapper<?> mapper : mappers) {
                assertEquals(List.of(1L), map(NARROW, mapper));
                assertEquals(List.of(2L, "n2", 20), map(WIDE, mapper));
                assertEquals(List.of(30, "n3", 3L), map(REORDERED, mapper));
            }

            final Jdbc.RowMapper<Map<String, Object>> mapMapper = builder.toMap(IntFunctions.ofLinkedHashMap());
            assertEquals(Map.of("id", 1L), map(NARROW, mapMapper));
            assertEquals(List.of("age", "name", "id"), new ArrayList<>(map(REORDERED, mapMapper).keySet()));

            final Jdbc.RowMapper<Map<String, Object>> labelFinisher = builder.to((labels, row) -> {
                final Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 0; i < labels.size(); i++) {
                    m.put(labels.get(i), row.get(i));
                }
                return m;
            });
            assertEquals(Map.of("id", 2L, "name", "n2", "age", 20), map(WIDE, labelFinisher));
            assertEquals(Map.of("id", 1L), map(NARROW, labelFinisher));
        }

        @Test
        void rowMapperBuilderRevalidatesConfiguredIndexForNewResultSet() throws SQLException {
            final Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().getInt(3).toArray();

            assertArrayEquals(new Object[] { 2L, "n2", 20 }, map(WIDE, mapper));
            assertThrows(IllegalArgumentException.class, () -> map(NARROW, mapper));
            assertArrayEquals(new Object[] { 30, "n3", 3 }, map(REORDERED, mapper));
        }

        @Test
        void biRowMapperToBeanReinitializesForEachResultSetLayout() throws SQLException {
            final Jdbc.BiRowMapper<StatefulPerson> mapper = Jdbc.BiRowMapper.to(StatefulPerson.class);

            assertPerson(1L, null, null, mapBi(NARROW, mapper));
            assertPerson(2L, "n2", 20, mapBi(WIDE, mapper));
            assertPerson(3L, "n3", 30, mapBi(REORDERED, mapper));
            assertPerson(1L, null, null, mapBi(NARROW, mapper));

            final Jdbc.BiRowMapper<StatefulPerson> prefixMapper = Jdbc.BiRowMapper.to(StatefulPerson.class, Map.of("p", "person"));

            assertPerson(1L, null, null, mapBi(NARROW, prefixMapper));
            assertPerson(3L, "n3", 30, mapBi(REORDERED, prefixMapper));
            assertPerson(2L, "n2", 20, mapBi(WIDE, prefixMapper));
        }

        @Test
        void biRowMapperToContainerTargetsReinitializeForEachResultSetLayout() throws SQLException {
            final Jdbc.BiRowMapper<Object[]> arrayMapper = Jdbc.BiRowMapper.to(Object[].class, label -> true, label -> label);
            final Jdbc.BiRowMapper<List<Object>> listMapper = cast(Jdbc.BiRowMapper.to(List.class, label -> true, label -> label));
            final Jdbc.BiRowMapper<Map<String, Object>> filteredMapMapper = cast(
                    Jdbc.BiRowMapper.to(LinkedHashMap.class, label -> true, label -> label.toUpperCase(Locale.ROOT)));
            final Jdbc.BiRowMapper<Map<String, Object>> mapMapper = cast(Jdbc.BiRowMapper.to(LinkedHashMap.class));

            for (final Jdbc.BiRowMapper<List<Object>> mapper : List.of(arrayMapper.andThen(Arrays::asList), listMapper)) {
                assertEquals(List.of(1L), mapBi(NARROW, mapper));
                assertEquals(List.of(2L, "n2", 20), mapBi(WIDE, mapper));
                assertEquals(List.of(30, "n3", 3L), mapBi(REORDERED, mapper));
                assertEquals(List.of(1L), mapBi(NARROW, mapper));
            }

            assertEquals(Map.of("ID", 1L), mapBi(NARROW, filteredMapMapper));
            assertEquals(List.of("AGE", "NAME", "ID"), new ArrayList<>(mapBi(REORDERED, filteredMapMapper).keySet()));
            assertEquals(Map.of("id", 1L), mapBi(NARROW, mapMapper));
            assertEquals(List.of("id", "name", "age"), new ArrayList<>(mapBi(WIDE, mapMapper).keySet()));
        }

        @Test
        void biRowMapperToScalarRevalidatesColumnCountForNewResultSet() throws SQLException {
            final Jdbc.BiRowMapper<Long> mapper = Jdbc.BiRowMapper.to(Long.class);

            assertEquals(1L, mapBi(NARROW, mapper));
            assertThrows(IllegalArgumentException.class, () -> mapBi(WIDE, mapper));
            assertEquals(1L, mapBi(NARROW, mapper));
        }

        @Test
        void biRowMapperToMapVariantsReinitializeForEachResultSetLayout() throws SQLException {
            final List<Jdbc.BiRowMapper<Map<String, Object>>> mappers = List.of(Jdbc.BiRowMapper.toMap(label -> label.toUpperCase(Locale.ROOT)),
                    Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.builder().build()),
                    Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(StatefulPerson.class), label -> label.toUpperCase(Locale.ROOT), IntFunctions.ofMap()),
                    Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(StatefulPerson.class), (key, value) -> true, IntFunctions.ofMap()));

            for (final Jdbc.BiRowMapper<Map<String, Object>> mapper : mappers) {
                final Map<String, Object> narrow = upperKeys(mapBi(NARROW, mapper));
                final Map<String, Object> wide = upperKeys(mapBi(WIDE, mapper));
                final Map<String, Object> reordered = upperKeys(mapBi(REORDERED, mapper));

                assertEquals(Map.of("ID", 1L), narrow);
                assertEquals(Map.of("ID", 2L, "NAME", "n2", "AGE", 20), wide);
                assertEquals(Map.of("ID", 3L, "NAME", "n3", "AGE", 30), reordered);
            }
        }

        @Test
        void biRowMapperDisposableArraysReinitializeForEachResultSetLayout() throws SQLException {
            final Jdbc.BiRowMapper<List<Object>> untyped = Jdbc.BiRowMapper.toDisposableObjArray().andThen(DisposableObjArray::toList);
            final Jdbc.BiRowMapper<List<Object>> typed = Jdbc.BiRowMapper.toDisposableObjArray(StatefulPerson.class).andThen(DisposableObjArray::toList);

            for (final Jdbc.BiRowMapper<List<Object>> mapper : List.of(untyped, typed)) {
                assertEquals(List.of(1L), mapBi(NARROW, mapper));
                assertEquals(List.of(2L, "n2", 20), mapBi(WIDE, mapper));
                final List<Object> reordered = mapBi(REORDERED, mapper);
                assertEquals(List.of(30, "n3", 3L), reordered);
                assertEquals(Integer.class, reordered.get(0).getClass());
            }
        }

        @Test
        void biRowMapperBuilderMappersReinitializeForEachResultSetLayout() throws SQLException {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().getLong("id");
            final Jdbc.BiRowMapper<StatefulPerson> beanMapper = builder.to(StatefulPerson.class);

            assertPerson(1L, null, null, mapBi(NARROW, beanMapper));
            assertPerson(2L, "n2", 20, mapBi(WIDE, beanMapper));
            assertPerson(3L, "n3", 30, mapBi(REORDERED, beanMapper));

            final Jdbc.BiRowMapper<Object[]> arrayMapper = builder.to(Object[].class);
            final Jdbc.BiRowMapper<List<Object>> listMapper = cast(builder.to(List.class));

            for (final Jdbc.BiRowMapper<List<Object>> mapper : List.of(arrayMapper.andThen(Arrays::asList), listMapper)) {
                assertEquals(List.of(1L), mapBi(NARROW, mapper));
                assertEquals(List.of(2L, "n2", 20), mapBi(WIDE, mapper));
                assertEquals(List.of(30, "n3", 3L), mapBi(REORDERED, mapper));
            }

            final Jdbc.BiRowMapper<Map<String, Object>> mapMapper = cast(builder.to(LinkedHashMap.class));
            assertEquals(Map.of("id", 1L), mapBi(NARROW, mapMapper));
            assertEquals(List.of("age", "name", "id"), new ArrayList<>(mapBi(REORDERED, mapMapper).keySet()));

            final Jdbc.BiRowMapper<Long> scalarMapper = builder.to(Long.class);
            assertEquals(1L, mapBi(NARROW, scalarMapper));
            assertThrows(IllegalArgumentException.class, () -> mapBi(WIDE, scalarMapper));
        }

        @Test
        void biRowMapperBuilderScalarChecksColumnCountOnEveryCallForSameResultSet() throws SQLException {
            final Jdbc.BiRowMapper<Long> mapper = Jdbc.BiRowMapper.builder().to(Long.class);

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(WIDE)) {
                rs.next();

                assertEquals(2L, mapper.apply(rs, List.of("id")));
                assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs, List.of("id", "name")));
                assertEquals(2L, mapper.apply(rs, List.of("id")));
            }
        }

        @Test
        void biRowMapperBuilderRevalidatesConfiguredNameForNewResultSet() throws SQLException {
            final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().getString("name");
            final Jdbc.BiRowMapper<Map<String, Object>> mapper = cast(builder.to(LinkedHashMap.class));

            assertEquals(Map.of("id", 2L, "name", "n2", "age", 20), mapBi(WIDE, mapper));
            assertThrows(IllegalArgumentException.class, () -> mapBi(NARROW, mapper));
            assertEquals(Map.of("age", 30, "name", "n3", "id", 3L), mapBi(REORDERED, mapper));
            assertEquals(List.of("age", "name", "id"), new ArrayList<>(mapBi(REORDERED, mapper).keySet()));

            final Jdbc.BiRowMapper<StatefulPerson> beanMapper = builder.to(StatefulPerson.class);
            assertPerson(2L, "n2", 20, mapBi(WIDE, beanMapper));
            assertThrows(IllegalArgumentException.class, () -> mapBi(NARROW, beanMapper));
            assertPerson(3L, "n3", 30, mapBi(REORDERED, beanMapper));
            assertPerson(2L, "n2", 20, mapBi(WIDE, beanMapper));
        }

        @Test
        void biRowMapperToBeanRetriesAfterUnmatchedColumn() throws SQLException {
            final Jdbc.BiRowMapper<StatefulPerson> mapper = Jdbc.BiRowMapper.to(StatefulPerson.class);
            final Jdbc.BiRowMapper<StatefulPerson> prefixMapper = Jdbc.BiRowMapper.to(StatefulPerson.class, Map.of("p", "person"));

            for (final Jdbc.BiRowMapper<StatefulPerson> m : List.of(mapper, prefixMapper)) {
                assertPerson(2L, "n2", 20, mapBi(WIDE, m));
                assertThrows(IllegalArgumentException.class, () -> mapBi(UNMATCHED, m));
                assertPerson(3L, "n3", 30, mapBi(REORDERED, m));
                assertPerson(1L, null, null, mapBi(NARROW, m));
                assertThrows(IllegalArgumentException.class, () -> mapBi(UNMATCHED, m));
                assertPerson(2L, "n2", 20, mapBi(WIDE, m));
            }

            assertPerson(4L, null, null, mapBi(UNMATCHED, Jdbc.BiRowMapper.to(StatefulPerson.class, true)));
        }

        @Test
        void biRowMapperToMapRetriesFailedNameConversionWithoutCachingPartialKeys() throws SQLException {
            final int[] conversions = { 0 };
            final boolean[] failed = { false };
            final Function<String, String> converter = label -> {
                conversions[0]++;
                if ("name".equals(label) && !failed[0]) {
                    failed[0] = true;
                    throw new IllegalStateException("conversion failed");
                }
                return label.toUpperCase(Locale.ROOT);
            };

            for (final Jdbc.BiRowMapper<Map<String, Object>> mapper : List.of(Jdbc.BiRowMapper.toMap(converter),
                    Jdbc.BiRowMapper.toMap(converter, IntFunctions.ofLinkedHashMap()))) {
                conversions[0] = 0;
                failed[0] = false;

                assertThrows(IllegalStateException.class, () -> mapBi(WIDE, mapper));
                assertEquals(2, conversions[0]);
                assertEquals(Map.of("ID", 2L, "NAME", "n2", "AGE", 20), mapBi(WIDE, mapper));
                assertEquals(5, conversions[0]);
                assertEquals(Map.of("ID", 1L), mapBi(NARROW, mapper));
                assertEquals(6, conversions[0]);
            }
        }

        @Test
        void statefulMappersTreatOneReusedResultSetObjectAsTheSameResultSet() throws SQLException {
            final ReexecutableResultSet reused = new ReexecutableResultSet();
            reused.execute(List.of("id"), 1L);

            final Jdbc.RowMapper<Object[]> arrayMapper = Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT);
            final Jdbc.BiRowMapper<Map<String, Object>> mapMapper = Jdbc.BiRowMapper.toMap(label -> label.toUpperCase(Locale.ROOT));

            assertArrayEquals(new Object[] { 1L }, arrayMapper.apply(reused.rs));
            assertEquals(Map.of("ID", 1L), mapMapper.apply(reused.rs, JdbcUtil.getColumnLabels(reused.rs)));

            reused.execute(List.of("name", "id"), "n2", 2L);

            assertArrayEquals(new Object[] { "n2" }, arrayMapper.apply(reused.rs));
            assertEquals(Map.of("NAME", "n2", "ID", 2L), mapMapper.apply(reused.rs, JdbcUtil.getColumnLabels(reused.rs)));

            assertArrayEquals(new Object[] { "n2", 2L }, Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT).apply(reused.rs));
            assertEquals(Map.of("NAME", "n2", "ID", 2L),
                    Jdbc.BiRowMapper.toMap(label -> label.toUpperCase(Locale.ROOT)).apply(reused.rs, JdbcUtil.getColumnLabels(reused.rs)));

            final ReexecutableResultSet fresh = new ReexecutableResultSet();
            fresh.execute(List.of("id", "name"), 3L, "n3");
            assertArrayEquals(new Object[] { 3L, "n3" }, arrayMapper.apply(fresh.rs));
            assertEquals(Map.of("ID", 3L, "NAME", "n3"), mapMapper.apply(fresh.rs, JdbcUtil.getColumnLabels(fresh.rs)));
        }

        @Test
        void clearedResultSetReferenceDoesNotBindANullResultSet() throws Exception {
            final Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.toArray((rs, columnIndex) -> "x");
            final java.lang.ref.WeakReference<ResultSet> collected = applyToUnreachableResultSet(mapper);

            for (int i = 0; i < 100 && collected.get() != null; i++) {
                System.gc();
                Thread.sleep(10);
            }

            org.junit.jupiter.api.Assumptions.assumeTrue(collected.get() == null, "the result set was not garbage-collected");
            assertThrows(IllegalArgumentException.class, () -> mapper.apply(null));
        }

        private static java.lang.ref.WeakReference<ResultSet> applyToUnreachableResultSet(final Jdbc.RowMapper<Object[]> mapper) throws SQLException {
            final ReexecutableResultSet unreachable = new ReexecutableResultSet();
            unreachable.execute(List.of("id"), 1L);
            assertArrayEquals(new Object[] { "x" }, mapper.apply(unreachable.rs));
            return new java.lang.ref.WeakReference<>(unreachable.rs);
        }

        @Test
        void rowConsumersReinitializeForEachResultSetLayout() throws SQLException {
            final List<List<Object>> rows = new ArrayList<>();
            final List<Object> columnRow = new ArrayList<>();
            final Jdbc.RowConsumer forEachColumn = Jdbc.RowConsumer.forEachColumn((rs, columnIndex) -> columnRow.add(rs.getObject(columnIndex)));
            final List<Jdbc.RowConsumer> consumers = List.of(Jdbc.RowConsumer.forDisposableObjArray(row -> rows.add(row.toList())),
                    Jdbc.RowConsumer.forDisposableObjArray(StatefulPerson.class, row -> rows.add(row.toList())), rs -> {
                        columnRow.clear();
                        forEachColumn.accept(rs);
                        rows.add(new ArrayList<>(columnRow));
                    });

            for (final Jdbc.RowConsumer consumer : consumers) {
                rows.clear();
                consume(WIDE, consumer);
                consume(NARROW, consumer);
                consume(REORDERED, consumer);

                assertEquals(List.of(List.of(2L, "n2", 20), List.of(1L), List.of(30, "n3", 3L)), rows);
            }

            final List<Object> labelsAndRows = new ArrayList<>();
            final List<Jdbc.BiRowConsumer> biConsumers = List.of(Jdbc.BiRowConsumer.forDisposableObjArray((labels, row) -> labelsAndRows.add(row.toList())),
                    Jdbc.BiRowConsumer.forDisposableObjArray(StatefulPerson.class, (labels, row) -> labelsAndRows.add(row.toList())));

            for (final Jdbc.BiRowConsumer consumer : biConsumers) {
                labelsAndRows.clear();
                consumeBi(NARROW, consumer);
                consumeBi(WIDE, consumer);
                consumeBi(REORDERED, consumer);

                assertEquals(List.of(List.of(1L), List.of(2L, "n2", 20), List.of(30, "n3", 3L)), labelsAndRows);
            }
        }

        @Test
        void rowExtractorsReinitializeForEachResultSetLayout() throws SQLException {
            for (final Jdbc.RowExtractor extractor : List.of(Jdbc.RowExtractor.forType(StatefulPerson.class), Jdbc.RowExtractor.builder().build())) {
                assertEquals(List.of(1L), extract(NARROW, extractor, 1));
                assertEquals(List.of(2L, "n2", 20), extract(WIDE, extractor, 3));
                assertEquals(List.of(30, "n3", 3L), extract(REORDERED, extractor, 3));
                assertEquals(List.of(1L), extract(NARROW, extractor, 1));
            }

            final Jdbc.ResultExtractor<Dataset> toDataset = Jdbc.ResultExtractor.toDataset(Jdbc.RowExtractor.forType(StatefulPerson.class));

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(NARROW)) {
                assertEquals(List.of("id"), toDataset.apply(rs).columnNames());
            }

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(REORDERED)) {
                final Dataset dataset = toDataset.apply(rs);
                assertEquals(List.of("age", "name", "id"), dataset.columnNames());
                assertEquals(Integer.valueOf(30), dataset.get(0, 0));
                assertEquals(Long.valueOf(3L), dataset.get(0, 2));
            }
        }

        @Test
        void rowExtractorWithConfiguredLabelsKeepsItsMapping() throws SQLException {
            final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(StatefulPerson.class, List.of("id", "name", "age"));

            assertEquals(List.of(2L, "n2", 20), extract(WIDE, extractor, 3));
            assertEquals(List.of(30L, "n3", 3), extract(REORDERED, extractor, 3));
        }

        @Test
        void rowExtractorWithNullOrEmptyLabelsDiscoversTheLabelsOfEachResultSet() throws SQLException {
            for (final List<String> noLabels : Arrays.asList((List<String>) null, List.<String> of())) {
                final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.forType(StatefulPerson.class, noLabels);

                assertEquals(List.of(1L), extract(NARROW, extractor, 1));
                assertEquals(List.of(30, "n3", 3L), extract(REORDERED, extractor, 3));
                assertEquals(List.of(2L, "n2", 20), extract(WIDE, extractor, 3));
            }
        }

        @Test
        void sameResultSetReadsMetadataOnce() throws SQLException {
            final int[] metadataCalls = { 0 };

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT X AS \"id\" FROM SYSTEM_RANGE(1, 5)")) {
                final ResultSet counting = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                        (proxy, method, args) -> {
                            if ("getMetaData".equals(method.getName())) {
                                metadataCalls[0]++;
                            }
                            try {
                                return method.invoke(rs, args);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });

                final Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.RowMapper.builder().toMap();
                int rows = 0;

                while (counting.next()) {
                    assertEquals(1, mapper.apply(counting).size());
                    rows++;
                }

                assertEquals(5, rows);
                assertEquals(1, metadataCalls[0]);
            }
        }

        @Test
        void biRowMapperBuilderConvertsValuesForRecordComponents() throws SQLException {
            final Jdbc.BiRowMapper<StatefulPersonRecord> mapper = Jdbc.BiRowMapper.builder().getInt("id").getLong("age").to(StatefulPersonRecord.class);

            final StatefulPersonRecord wide = mapBi(WIDE, mapper);
            assertEquals(new StatefulPersonRecord(2L, "n2", 20), wide);
            assertEquals(new StatefulPersonRecord(3L, "n3", 30), mapBi(REORDERED, mapper));

            final Jdbc.BiRowMapper<StatefulPrimitiveRecord> primitiveMapper = Jdbc.BiRowMapper.builder()
                    .getInt("id")
                    .getString("age")
                    .to(StatefulPrimitiveRecord.class);
            assertEquals(new StatefulPrimitiveRecord(2L, "n2", 20L), mapBi(WIDE, primitiveMapper));
        }

        @Test
        void biRowMapperBuilderRecordKeepsNullAndMatchingValues() throws SQLException {
            final Jdbc.BiRowMapper<StatefulPersonRecord> mapper = Jdbc.BiRowMapper.builder().to(StatefulPersonRecord.class, true);

            assertEquals(new StatefulPersonRecord(1L, null, 0), mapBi(NARROW, mapper));
            assertEquals(new StatefulPersonRecord(2L, "n2", 20), mapBi(WIDE, mapper));

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT CAST(NULL AS BIGINT) AS \"id\", CAST(NULL AS VARCHAR) AS \"name\", 5 AS \"age\"")) {
                rs.next();
                final Jdbc.BiRowMapper<StatefulPersonRecord> nullMapper = Jdbc.BiRowMapper.builder().getObject("id", Long.class).to(StatefulPersonRecord.class);
                final StatefulPersonRecord result = nullMapper.apply(rs, JdbcUtil.getColumnLabels(rs));
                assertNull(result.id());
                assertNull(result.name());
                assertEquals(5, result.age());
            }
        }

        @Test
        void biRowMapperBuilderMutableBeanStillConverts() throws SQLException {
            final Jdbc.BiRowMapper<StatefulPerson> mapper = Jdbc.BiRowMapper.builder().getInt("id").getLong("age").to(StatefulPerson.class);

            assertPerson(2L, "n2", 20, mapBi(WIDE, mapper));
        }

        private static final class ReexecutableResultSet {
            private List<String> labels = List.of();
            private Object[] row = {};

            private final ResultSetMetaData metaData = (ResultSetMetaData) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> switch (method.getName()) {
                        case "getColumnCount" -> labels.size();
                        case "getColumnLabel", "getColumnName" -> labels.get((Integer) args[0] - 1);
                        case "toString" -> "ReexecutableResultSetMetaData";
                        default -> unsupported(method);
                    });

            final ResultSet rs = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getMetaData" -> metaData;
                        case "getObject" -> args.length == 1 && args[0] instanceof Integer index ? row[index - 1] : unsupported(method);
                        case "getInt" -> args[0] instanceof Integer index ? ((Number) row[index - 1]).intValue() : unsupported(method);
                        case "wasNull" -> false;
                        case "toString" -> "ReexecutableResultSet";
                        default -> unsupported(method);
                    });

            void execute(final List<String> labels, final Object... row) {
                this.labels = labels;
                this.row = row;
            }

            private static Object unsupported(final Method method) {
                throw new UnsupportedOperationException(method.getName());
            }
        }

        private <T> T map(final String sql, final Jdbc.RowMapper<? extends T> mapper) throws SQLException {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                rs.next();
                return mapper.apply(rs);
            }
        }

        private <T> T mapBi(final String sql, final Jdbc.BiRowMapper<? extends T> mapper) throws SQLException {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                rs.next();
                return mapper.apply(rs, JdbcUtil.getColumnLabels(rs));
            }
        }

        private void consume(final String sql, final Jdbc.RowConsumer consumer) throws SQLException {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                rs.next();
                consumer.accept(rs);
            }
        }

        private void consumeBi(final String sql, final Jdbc.BiRowConsumer consumer) throws SQLException {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                rs.next();
                consumer.accept(rs, JdbcUtil.getColumnLabels(rs));
            }
        }

        private List<Object> extract(final String sql, final Jdbc.RowExtractor extractor, final int expectedColumnCount) throws SQLException {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                rs.next();
                final Object[] output = new Object[3];
                extractor.accept(rs, output);
                return Arrays.asList(output).subList(0, expectedColumnCount);
            }
        }

        @SuppressWarnings("unchecked")
        private static <T> T cast(final Object obj) {
            return (T) obj;
        }

        private static Map<String, Object> upperKeys(final Map<String, Object> map) {
            final Map<String, Object> result = N.newHashMap(map.size());
            map.forEach((k, v) -> result.put(k.toUpperCase(Locale.ROOT), v));
            return result;
        }

        private static void assertPerson(final Long id, final String name, final Integer age, final StatefulPerson person) {
            assertEquals(id, person.getId());
            assertEquals(name, person.getName());
            assertEquals(age, person.getAge());
        }
    }

    // Scratch row retention & reentrancy tests

    @Nested
    class ScratchRowRetentionTests {
        private static final List<String> LABELS = List.of("first", "second");

        enum Factory {
            FINISHER, LABEL_FINISHER, FILTERED_MAP, MAP, CONVERTED_MAP, CONSUMER, TYPED_CONSUMER, BI_CONSUMER, TYPED_BI_CONSUMER
        }

        @Test
        void nestedColumnReadKeepsTheOuterRowWidth() throws SQLException {
            final ResultSet inner = resultSet(new Object[] { "inner" }, null);
            final Object[] values = { "outer", "payload" };
            final var builder = Jdbc.RowMapper.builder();
            for (final Jdbc.RowMapper<?> mapper : List.of(Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT),
                    Jdbc.RowMapper.toList(Jdbc.ColumnGetter.GET_OBJECT), builder.toArray(), builder.toList(), builder.toMap())) {
                final ResultSet outer = resultSet(values, null, () -> mapper.apply(inner));
                assertCopiedResult(mapper.apply(outer), values);
            }
        }

        @Test
        void nestedColumnFailureDoesNotReplaceTheOuterLayout() throws SQLException {
            final SQLException failure = new SQLException("inner read");
            final ResultSet inner = resultSet(new Object[] { "inner" }, failure);
            final Object[] values = { "outer", "payload" };
            final var builder = Jdbc.BiRowMapper.builder();
            for (final Jdbc.BiRowMapper<?> mapper : List.of(builder.to(Object[].class), builder.to(List.class), builder.to(Map.class),
                    builder.to(ScratchPayloadRow.class), Jdbc.BiRowMapper.to(Map.class, name -> true, null, false),
                    Jdbc.BiRowMapper.to(ScratchPayloadRow.class), Jdbc.BiRowMapper.to(ScratchPayloadRow.class, Map.of("p", "first")),
                    Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(ScratchPayloadRow.class)), Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.builder().build()))) {
                final ResultSet outer = resultSet(values, null,
                        () -> assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(inner, List.of("first")))));
                assertCopiedResult(mapper.apply(outer, LABELS), values);
            }
        }

        @Test
        void nestedReadWithReorderedLabelsDoesNotMoveTheConfiguredGetter() throws SQLException {
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.builder().get("first", (rs, index) -> "tag:" + rs.getObject(index)).to(Map.class);
            final ResultSet inner = resultSet(new Object[] { "other", "inner" }, null);
            final ResultSet outer = resultSet(new Object[] { "outer", "payload" }, null,
                    () -> assertEquals(Map.of("first", "tag:inner", "second", "other"), mapper.apply(inner, List.of("second", "first"))));

            assertEquals(Map.of("first", "tag:outer", "second", "payload"), mapper.apply(outer, LABELS));
        }

        @Test
        void mapSupplierCanReadAnotherResultWithoutReplacingTheOuterKeys() throws SQLException {
            final ResultSet inner = resultSet(new Object[] { "inner" }, null);
            final ResultSet outer = resultSet(new Object[] { "outer", "payload" }, null);
            final Jdbc.BiRowMapper<?>[] mapper = new Jdbc.BiRowMapper<?>[1];
            mapper[0] = Jdbc.BiRowMapper.toMap(name -> name, size -> {
                if (size == 2) {
                    assertEquals(Map.of("other", "inner"), assertDoesNotThrow(() -> mapper[0].apply(inner, List.of("other"))));
                }
                return new HashMap<>();
            });
            assertEquals(Map.of("first", "outer", "second", "payload"), mapper[0].apply(outer, LABELS));
        }

        @Test
        void perColumnConsumerFinishesTheOuterRowAfterReadingAShorterResult() throws SQLException {
            final ResultSet inner = resultSet(new Object[] { "inner" }, null);
            final ResultSet outer = resultSet(new Object[] { "outer", "payload" }, null);
            final List<Object> visited = new ArrayList<>();
            final Jdbc.RowConsumer[] reader = new Jdbc.RowConsumer[1];
            reader[0] = Jdbc.RowConsumer.forEachColumn((rs, index) -> {
                visited.add(rs.getObject(index));
                if (rs == outer && index == 1) {
                    reader[0].accept(inner);
                }
            });

            reader[0].accept(outer);
            assertEquals(List.of("outer", "inner", "payload"), visited);
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void nestedReadDoesNotClearOrReplaceTheOuterCallbackRow(final Factory factory) throws Exception {
            final Callback[] callback = new Callback[1];
            final List<DisposableObjArray> views = new ArrayList<>();
            final Object[] outer = { "outer", "payload" };
            final Object[] inner = { "inner", "other" };
            final SQLException failure = new SQLException("nested column");
            callback[0] = callback(factory, row -> {
                views.add(row);
                if ("outer".equals(row.get(0))) {
                    try {
                        assertCopiedResult(callback[0].invoke(resultSet(inner, null)), inner);
                        assertEquals(List.of(outer), row.toList());
                        assertSame(failure, assertThrows(SQLException.class, () -> callback[0].invoke(resultSet(inner, failure))));
                        assertEquals(List.of(outer), row.toList());
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                }
            });

            assertCopiedResult(callback[0].invoke(resultSet(outer, null)), outer);
            assertEquals(2, views.size());
            for (final DisposableObjArray view : views) {
                assertNull(view.get(0));
                assertNull(view.get(1));
            }
            assertReleased(scratch(callback[0].owner()));
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void releasesScratchAfterSuccessAndKeepsCopiedResults(final Factory factory) throws Exception {
            final List<List<Object>> copiedRows = new ArrayList<>();
            final Callback callback = callback(factory, row -> copiedRows.add(row.toList()));
            final Object[] values = { new byte[1024], new Object() };
            final ResultSet rs = resultSet(values, null);
            final Object firstResult = callback.invoke(rs);
            final Object[] scratch = scratch(callback.owner());

            assertReleased(scratch);
            assertSame(values[0], copiedRows.get(0).get(0));
            assertSame(values[1], copiedRows.get(0).get(1));
            assertCopiedResult(firstResult, values);

            final Object firstPayload = values[0];
            values[0] = new byte[2048];
            values[1] = new Object();
            final Object secondResult = callback.invoke(rs);

            assertSame(scratch, scratch(callback.owner()), "The empty scratch array should still be reused");
            assertReleased(scratch);
            assertSame(firstPayload, copiedRows.get(0).get(0));
            assertSame(values[0], copiedRows.get(1).get(0));
            assertCopiedResult(secondResult, values);
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void releasesPartiallyFilledScratchWhenAColumnReadFails(final Factory factory) throws Exception {
            final SQLException failure = new SQLException("second column failed");
            final Callback callback = callback(factory, row -> {
                throw new AssertionError("No callback should run after a failed column read");
            });

            assertSame(failure, assertThrows(SQLException.class, () -> callback.invoke(resultSet(new Object[] { new byte[1024], null }, failure))));
            assertReleased(scratch(callback.owner()));
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void releasesScratchWhenTheCallbackOrExtractorFails(final Factory factory) throws Exception {
            final IllegalStateException failure = new IllegalStateException("callback failed");
            final Callback callback = callback(factory, row -> {
                throw failure;
            });

            assertSame(failure,
                    assertThrows(IllegalStateException.class, () -> callback.invoke(resultSet(new Object[] { new byte[1024], new Object() }, null))));
            assertReleased(scratch(callback.owner()));
        }

        @Test
        void rejectedMapValuesAreNotRetained() throws Exception {
            final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor(row -> {
            }), (name, value) -> false, HashMap::new);

            assertTrue(mapper.apply(resultSet(new Object[] { new byte[1024], new Object() }, null), LABELS).isEmpty());
            assertReleased(scratch(mapper));
        }

        @Test
        void releasesScratchWhenMapConstructionFailsAfterExtraction() throws Exception {
            final IllegalStateException failure = new IllegalStateException("map construction failed");
            final Jdbc.RowExtractor extractor = extractor(row -> {
            });
            final List<Jdbc.BiRowMapper<Map<String, Object>>> mappers = List.of(Jdbc.BiRowMapper.toMap(extractor, (name, value) -> {
                throw failure;
            }, HashMap::new), Jdbc.BiRowMapper.toMap(extractor, (name, value) -> true, size -> {
                throw failure;
            }), Jdbc.BiRowMapper.toMap(extractor, name -> name, size -> {
                throw failure;
            }), Jdbc.BiRowMapper.toMap(extractor, (name, value) -> true, size -> failingMap(failure)),
                    Jdbc.BiRowMapper.toMap(extractor, name -> name, size -> failingMap(failure)));

            for (final Jdbc.BiRowMapper<Map<String, Object>> mapper : mappers) {
                assertSame(failure,
                        assertThrows(IllegalStateException.class, () -> mapper.apply(resultSet(new Object[] { new byte[1024], new Object() }, null), LABELS)));
                assertReleased(scratch(mapper));
            }
        }

        @Test
        void mappersReturningDisposableViewsKeepTheirValuesUntilReuse() throws SQLException {
            final List<Throwables.Function<ResultSet, DisposableObjArray, SQLException>> mappers = List.of(Jdbc.RowMapper.toDisposableObjArray(),
                    Jdbc.RowMapper.toDisposableObjArray(ScratchPayloadRow.class), rs -> Jdbc.BiRowMapper.toDisposableObjArray().apply(rs, LABELS),
                    rs -> Jdbc.BiRowMapper.toDisposableObjArray(ScratchPayloadRow.class).apply(rs, LABELS));

            for (final Throwables.Function<ResultSet, DisposableObjArray, SQLException> mapper : mappers) {
                final Object[] values = { new byte[1024], new Object() };
                final DisposableObjArray result = mapper.apply(resultSet(values, null));

                assertSame(values[0], result.get(0));
                assertSame(values[1], result.get(1));
            }
        }

        private static Callback callback(final Factory factory, final Consumer<DisposableObjArray> receiver) {
            return switch (factory) {
                case FINISHER -> mapper(Jdbc.RowMapper.builder().to(row -> {
                    receiver.accept(row);
                    return row.toList();
                }));
                case LABEL_FINISHER -> mapper(Jdbc.RowMapper.builder().to((labels, row) -> {
                    assertEquals(LABELS, labels);
                    receiver.accept(row);
                    return row.toList();
                }));
                case FILTERED_MAP -> mapper(Jdbc.BiRowMapper.toMap(extractor(receiver), (name, value) -> true, HashMap::new));
                case MAP -> mapper(Jdbc.BiRowMapper.toMap(extractor(receiver)));
                case CONVERTED_MAP -> mapper(Jdbc.BiRowMapper.toMap(extractor(receiver), name -> name, HashMap::new));
                case CONSUMER -> consumer(Jdbc.RowConsumer.forDisposableObjArray(receiver));
                case TYPED_CONSUMER -> consumer(Jdbc.RowConsumer.forDisposableObjArray(ScratchPayloadRow.class, receiver));
                case BI_CONSUMER -> consumer(Jdbc.BiRowConsumer.forDisposableObjArray((labels, row) -> receiver.accept(row)));
                case TYPED_BI_CONSUMER -> consumer(Jdbc.BiRowConsumer.forDisposableObjArray(ScratchPayloadRow.class, (labels, row) -> receiver.accept(row)));
            };
        }

        private static Jdbc.RowExtractor extractor(final Consumer<DisposableObjArray> receiver) {
            return (rs, row) -> {
                row[0] = rs.getObject(1);
                row[1] = rs.getObject(2);
                receiver.accept(DisposableObjArray.wrap(row));
            };
        }

        private static Callback mapper(final Jdbc.RowMapper<?> mapper) {
            return new Callback(mapper, mapper::apply);
        }

        private static Callback mapper(final Jdbc.BiRowMapper<?> mapper) {
            return new Callback(mapper, rs -> mapper.apply(rs, LABELS));
        }

        private static Callback consumer(final Jdbc.RowConsumer consumer) {
            return new Callback(consumer, rs -> {
                consumer.accept(rs);
                return null;
            });
        }

        private static Callback consumer(final Jdbc.BiRowConsumer consumer) {
            return new Callback(consumer, rs -> {
                consumer.accept(rs, LABELS);
                return null;
            });
        }

        private record Callback(Object owner, Throwables.Function<ResultSet, Object, SQLException> action) {
            Object invoke(final ResultSet rs) throws SQLException {
                return action.apply(rs);
            }
        }

        private static Map<String, Object> failingMap(final RuntimeException failure) {
            return new HashMap<>() {
                @Override
                public Object put(final String key, final Object value) {
                    throw failure;
                }
            };
        }

        private static void assertCopiedResult(final Object result, final Object[] expected) {
            if (result instanceof Object[] row) {
                assertArrayEquals(expected, row);
            } else if (result instanceof ScratchPayloadRow row) {
                assertSame(expected[0], row.getFirst());
                assertSame(expected[1], row.getSecond());
            } else if (result instanceof Map<?, ?> map) {
                assertSame(expected[0], map.get("first"));
                assertSame(expected[1], map.get("second"));
            } else if (result instanceof List<?> list) {
                assertSame(expected[0], list.get(0));
                assertSame(expected[1], list.get(1));
            }
        }

        private static Object[] scratch(final Object callback) throws ReflectiveOperationException {
            for (final Field field : callback.getClass().getDeclaredFields()) {
                if (field.getType() == Object[].class) {
                    field.setAccessible(true);
                    return (Object[]) field.get(callback);
                }

                if (callback.getClass().isSynthetic() && field.getType().getEnclosingClass() == Jdbc.class && !field.getType().isInterface()) {
                    field.setAccessible(true);
                    return scratch(field.get(callback));
                }
            }

            throw new AssertionError("No scratch row found on " + callback.getClass());
        }

        private static void assertReleased(final Object[] scratch) {
            assertEquals(2, scratch.length);
            for (final Object value : scratch) {
                assertNull(value, "A reusable callback must not retain a row after its invocation ends");
            }
        }

        private static ResultSet resultSet(final Object[] values, final SQLException readFailure) {
            return resultSet(values, readFailure, null);
        }

        private static ResultSet resultSet(final Object[] values, final SQLException readFailure, final Throwables.Runnable<SQLException> beforeFirst) {
            final ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(JdbcRowMappingTest.class.getClassLoader(),
                    new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> switch (method.getName()) {
                        case "getColumnCount" -> values.length;
                        case "getColumnLabel", "getColumnName" -> LABELS.get((int) args[0] - 1);
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            return (ResultSet) Proxy.newProxyInstance(JdbcRowMappingTest.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getMetaData" -> metadata;
                        case "getObject" -> {
                            final int index = (int) args[0];
                            if (index == 1 && beforeFirst != null) {
                                beforeFirst.run();
                            }
                            if (index == values.length && readFailure != null) {
                                throw readFailure;
                            }
                            yield values[index - 1];
                        }
                        case "toString" -> "ScratchRetentionResultSet";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    // Mapper snapshot & failure cleanup tests

    @Nested
    class MapperSnapshotTests {
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void layoutComparisonRejectsBothShortAndLongLabelSequences(final boolean grow) throws SQLException {
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);
            final List<String> shorter = List.of("id");
            final List<String> longer = List.of("id", "name");
            final List<String> initial = grow ? shorter : longer;
            final List<String> current = grow ? longer : shorter;
            final List<String> labels = new AbstractList<>() {
                private boolean first = true;

                @Override
                public int size() {
                    if (first) {
                        first = false;
                        return initial.size();
                    }
                    return current.size();
                }

                @Override
                public String get(final int index) {
                    return current.get(index);
                }
            };
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn(1);
            when(rs.getObject(2)).thenReturn("one");
            mapper.apply(rs, initial);

            final Map<String, Object> expected = grow ? Map.of("id", 1, "name", "one") : Map.of("id", 1);
            assertEquals(expected, mapper.apply(rs, labels));
            assertEquals(expected, mapper.apply(rs, labels));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nestedMappingWhileCopyingLabelsCannotReplaceBuilderGetters(final boolean custom) throws SQLException {
            final Jdbc.BiRowMapper<?> mapper = custom ? Jdbc.BiRowMapper.builder(JdbcUtil::getColumnValue).to(Map.class)
                    : Jdbc.BiRowMapper.builder().to(Map.class);
            final ResultSet inner = mock(ResultSet.class);
            final ResultSet outer = mock(ResultSet.class);
            when(inner.getObject(1)).thenReturn("inner");
            when(outer.getObject(1)).thenReturn(1);
            when(outer.getObject(2)).thenReturn("one");
            final List<String> labels = new AbstractList<>() {
                @Override
                public int size() {
                    return 2;
                }

                @Override
                public String get(final int index) {
                    if (index == 0) {
                        try {
                            assertEquals(Map.of("key", "inner"), mapper.apply(inner, List.of("key")));
                        } catch (final SQLException e) {
                            throw new AssertionError(e);
                        }
                        return "id";
                    }
                    return "name";
                }
            };

            assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(outer, labels));
            assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(outer, labels));
        }

        @ParameterizedTest
        @ValueSource(strings = { "array", "list", "map", "converter", "custom", "bean", "disposable" })
        void columnPlansAndCacheUseTheSameLabelSnapshot(final String target) throws SQLException {
            final Jdbc.BiRowMapper<?> mapper = switch (target) {
                case "array" -> Jdbc.BiRowMapper.to(Object[].class, name -> true, null);
                case "list" -> Jdbc.BiRowMapper.to(List.class, name -> true, null);
                case "map" -> Jdbc.BiRowMapper.to(Map.class, name -> true, null);
                case "converter" -> Jdbc.BiRowMapper.toMap(name -> "out_" + name);
                case "custom" -> Jdbc.BiRowMapper.builder().get("value", Jdbc.ColumnGetter.GET_OBJECT).to(Map.class);
                case "bean" -> Jdbc.BiRowMapper.builder().to(SnapshotPayload.class);
                case "disposable" -> Jdbc.BiRowMapper.toDisposableObjArray(SnapshotPayload.class);
                default -> throw new AssertionError(target);
            };
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn("one");
            final CountingLabels labels = new CountingLabels("value");

            mapper.apply(rs, labels);
            mapper.apply(rs, labels);
            assertEquals(1, labels.reads, "One snapshot must supply both the column plan and the cached layout");
        }

        @ParameterizedTest
        @ValueSource(classes = { Object[].class, List.class, Map.class })
        void filteredRowsReleaseOnlyTheCellsReadBeforeFailure(final Class<?> target) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
            final SQLException failure = new SQLException("third");
            when(rs.getObject(2)).thenReturn(handle);
            when(rs.getObject(3)).thenThrow(failure);
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(target, name -> !"skip".equals(name), null);

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("skip", "handle", "bad"))));
            verify(rs, never()).getObject(1);
            verify(handle).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "typed", "builder", "converted", "default", "ordered", "converter" })
        void duplicateKeysReleaseOnlyHandlesMissingFromTheFinishedRow(final String mode) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array discarded = mock(java.sql.Array.class);
            final java.sql.SQLXML kept = mock(java.sql.SQLXML.class);
            when(rs.getObject(1)).thenReturn(discarded);
            when(rs.getObject(2)).thenReturn(kept);
            when(rs.getObject(3)).thenReturn(7);
            when(rs.getObject(4)).thenReturn(kept);
            final Jdbc.BiRowMapper<?> mapper = mapMapper(mode);
            final List<String> labels = mode.startsWith("convert") ? List.of("a1", "a2", "a3", "b4") : List.of("a", "a", "a", "b");
            final List<String> inputs = mode.equals("ordered") ? new java.util.LinkedList<>(labels) : labels;

            assertEquals(Map.of("a", 7, "b", kept), mapper.apply(rs, inputs));
            verify(discarded).free();
            verify(kept, never()).free();
            kept.free();
        }

        private static Jdbc.BiRowMapper<?> mapMapper(final String mode) {
            return switch (mode) {
                case "typed" -> Jdbc.BiRowMapper.to(Map.class);
                case "builder" -> Jdbc.BiRowMapper.builder().to(Map.class);
                case "converted" -> Jdbc.BiRowMapper.to(Map.class, null, key -> key.substring(0, 1));
                case "default" -> Jdbc.BiRowMapper.TO_MAP;
                case "ordered" -> Jdbc.BiRowMapper.TO_LINKED_HASH_MAP;
                case "converter" -> Jdbc.BiRowMapper.toMap(key -> key.substring(0, 1));
                default -> throw new AssertionError(mode);
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "typed", "builder", "converted", "default", "ordered", "converter" })
        void aMapCollisionPreservesHandlesUsedByEarlierAndLaterRows(final String mode) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array earlier = mock(java.sql.Array.class);
            final java.sql.SQLXML later = mock(java.sql.SQLXML.class);
            final java.sql.Array lost = mock(java.sql.Array.class);
            when(rs.next()).thenReturn(true, true, true, true, false);
            when(rs.getObject(1)).thenReturn(lost, earlier, later, lost);
            when(rs.getObject(2)).thenReturn(earlier, 2, 3, later);

            final List<String> labels = mode.startsWith("convert") ? List.of("a1", "a2") : List.of("a", "a");
            final List<?> rows = Jdbc.BiResultExtractor.toList(mapMapper(mode)).apply(rs, labels);
            assertEquals(List.of(Map.of("a", earlier), Map.of("a", 2), Map.of("a", 3), Map.of("a", later)), rows);
            verify(lost).free();
            verify(earlier, never()).free();
            verify(later, never()).free();
            earlier.free();
            later.free();
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void discardedMapHandlesShareCleanupWithCompleteAndPartialRows(final boolean partial, final boolean retained) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array displaced = mock(java.sql.Array.class);
            final java.sql.SQLXML other = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("read");
            final SQLException cleanup = new SQLException("discarded");
            when(rs.getObject(1)).thenReturn(displaced, displaced);
            when(rs.getObject(2)).thenReturn(retained ? displaced : other, other);
            if (partial) {
                when(rs.next()).thenReturn(true, true);
                when(rs.getObject(3)).thenReturn(other).thenThrow(read);
            } else {
                when(rs.next()).thenReturn(true, true).thenThrow(read);
                when(rs.getObject(3)).thenReturn(other);
            }
            doThrow(cleanup).when(displaced).free();
            final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_MAP);
            assertSame(read, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("key", "key", "other"))));
            assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
            verify(displaced).free();
            verify(other).free();
        }

        @Test
        void aFailedFreeOfADiscardedMapHandlePreventsTheWholeDelivery() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array lost = mock(java.sql.Array.class);
            final java.sql.SQLXML kept = mock(java.sql.SQLXML.class);
            final SQLException free = new SQLException("discarded");
            final SQLException secondary = new SQLException("kept");
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(lost);
            when(rs.getObject(2)).thenReturn(1, kept);
            doThrow(free).when(lost).free();
            doThrow(secondary).when(kept).free();

            final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_LINKED_HASH_MAP);
            assertSame(free, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("key", "key"))));
            assertEquals(List.of(secondary), List.of(free.getSuppressed()));
            verify(lost).free();
            verify(kept).free();
        }

        @Test
        void aFailedImmutableMapWrapperReleasesBothDisplacedAndRetainedValues() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array displaced = mock(java.sql.Array.class);
            final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
            final IllegalStateException wrapping = new IllegalStateException("wrap map");
            final SQLException cleanup = new SQLException("free");
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn(displaced);
            when(rs.getObject(2)).thenReturn(retained);
            when(rs.getObject(3)).thenReturn(retained);
            doThrow(cleanup).when(retained).free();

            final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.to(ImmutableMap.class));
            try (var maps = mockStatic(ImmutableMap.class, CALLS_REAL_METHODS)) {
                maps.when(() -> ImmutableMap.wrap(anyMap())).thenThrow(wrapping);
                assertSame(wrapping, assertThrows(IllegalStateException.class, () -> extractor.apply(rs, List.of("key", "key", "other"))));
            }
            assertEquals(List.of(cleanup), List.of(wrapping.getSuppressed()));
            verify(displaced).free();
            verify(retained).free();
        }

        @Test
        void mappingInAFilterDoesNotTransferOwnershipToTheOuterCollection() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSet nested = mock(ResultSet.class);
            final java.sql.Array discarded = mock(java.sql.Array.class);
            final java.sql.SQLXML outer = mock(java.sql.SQLXML.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn(outer);
            when(nested.getObject(1)).thenReturn(discarded);
            when(nested.getObject(2)).thenReturn(1);
            final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList((cursor, labels) -> {
                assertEquals(Map.of("x", 1), Jdbc.BiRowMapper.TO_MAP.apply(nested, List.of("x", "x")));
                verify(discarded).free();
                return true;
            }, Jdbc.BiRowMapper.TO_MAP);

            assertEquals(List.of(Map.of("key", outer)), extractor.apply(rs, List.of("key")));
            verify(discarded).free();
            verify(outer, never()).free();
            outer.free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "map", "ordered", "converter", "array", "list", "builderArray", "builderList", "builderMap" })
        void builtInMappersFreeEarlierCellsOnReadFailure(final String mode) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array handle = mock(java.sql.Array.class);
            final SQLException failure = new SQLException("read");
            when(rs.getObject(1)).thenReturn(handle);
            when(rs.getObject(2)).thenThrow(failure);
            final Jdbc.BiRowMapper<?> mapper = switch (mode) {
                case "map" -> Jdbc.BiRowMapper.TO_MAP;
                case "ordered" -> Jdbc.BiRowMapper.TO_LINKED_HASH_MAP;
                case "converter" -> Jdbc.BiRowMapper.toMap(key -> key);
                case "array" -> Jdbc.BiRowMapper.TO_ARRAY;
                case "list" -> Jdbc.BiRowMapper.TO_LIST;
                case "builderArray" -> Jdbc.BiRowMapper.builder().to(Object[].class);
                case "builderList" -> Jdbc.BiRowMapper.builder().to(List.class);
                case "builderMap" -> Jdbc.BiRowMapper.builder().to(Map.class);
                default -> throw new AssertionError(mode);
            };

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b"))));
            verify(handle).free();
        }

        @Test
        void convertedMapSupplierRetainsOwnershipOfExistingEntries() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array existing = mock(java.sql.Array.class);
            final Map<String, Object> supplied = new HashMap<>();
            supplied.put("a", existing);
            when(rs.getObject(1)).thenReturn(42);
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, size -> supplied);

            assertSame(supplied, mapper.apply(rs, List.of("a")));
            assertEquals(42, supplied.get("a"));
            verify(existing, never()).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void duplicateKeyCleanupPreservesEarlierReadFailureAndReleasesRemainingCells(final boolean failRead) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array discarded = mock(java.sql.Array.class);
            final java.sql.SQLXML live = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("read");
            final SQLException free = new SQLException("free");
            when(rs.getObject(1)).thenReturn(discarded);
            when(rs.getObject(2)).thenReturn(live);
            if (failRead) {
                when(rs.getObject(3)).thenThrow(read);
            }
            doThrow(free).when(discarded).free();
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);

            final SQLException thrown = assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("key", "key", "other")));
            assertSame(failRead ? read : free, thrown);
            assertEquals(failRead ? List.of(free) : List.of(), List.of(thrown.getSuppressed()));
            verify(discarded).free();
            verify(live).free();
        }

        @Test
        void readFailureCanRecoverHandlesEvenWhenTheMapValuesViewIsBroken() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array first = mock(java.sql.Array.class);
            final java.sql.SQLXML second = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("third column");
            final IllegalStateException scan = new IllegalStateException("values");
            final SQLException cleanup = new SQLException("first handle");
            when(rs.getObject(1)).thenReturn(first);
            when(rs.getObject(2)).thenReturn(second);
            when(rs.getObject(3)).thenThrow(read);
            doThrow(cleanup).when(first).free();
            final Map<String, Object> row = new LinkedHashMap<>() {
                @Override
                public Collection<Object> values() {
                    throw scan;
                }
            };
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

            assertSame(read, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c"))));
            assertEquals(List.of(scan, cleanup), List.of(read.getSuppressed()));
            verify(first).free();
            verify(second).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aBrokenEntryDoesNotHideTheRemainingReadableMapCells(final boolean fatal) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.SQLXML last = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("third column");
            final IllegalStateException scan = new IllegalStateException("values");
            final Throwable entryFailure = fatal ? new InternalError("entry") : new IllegalStateException("entry");
            @SuppressWarnings("unchecked")
            final Map.Entry<String, Object> first = mock(Map.Entry.class);
            when(first.getValue()).thenThrow(entryFailure);
            when(rs.getObject(1)).thenReturn("unreadable");
            when(rs.getObject(2)).thenReturn(last);
            when(rs.getObject(3)).thenThrow(read);
            final Map<String, Object> row = new LinkedHashMap<>() {
                @Override
                public Collection<Object> values() {
                    throw scan;
                }

                @Override
                public Set<Map.Entry<String, Object>> entrySet() {
                    return new LinkedHashSet<>(List.of(first, Map.entry("b", get("b"))));
                }
            };

            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);
            final Throwable expected = fatal ? entryFailure : read;
            assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, List.of("a", "b", "c"))));
            assertEquals(fatal ? List.of(scan) : List.of(scan, entryFailure), List.of(read.getSuppressed()));
            if (fatal) {
                assertEquals(List.of(read), List.of(entryFailure.getSuppressed()));
            }
            verify(last, fatal ? never() : times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aFailingValuesIteratorDoesNotReleaseEarlierHandlesAgain(final boolean fatal) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array first = mock(java.sql.Array.class);
            final SQLException read = new SQLException("third column");
            final IllegalStateException scan = new IllegalStateException("values");
            final InternalError vm = new InternalError("values");
            when(rs.getObject(1)).thenReturn(first);
            when(rs.getObject(2)).thenReturn("plain");
            when(rs.getObject(3)).thenThrow(read);
            final Map<String, Object> row = new LinkedHashMap<>() {
                @Override
                public Collection<Object> values() {
                    return new ArrayList<>(super.values()) {
                        @Override
                        public java.util.Iterator<Object> iterator() {
                            return stream().map(cell -> {
                                if (cell == first) {
                                    return cell;
                                }
                                if (fatal) {
                                    throw vm;
                                }
                                throw scan;
                            }).iterator();
                        }
                    };
                }
            };
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

            final Throwable expected = fatal ? vm : read;
            assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, List.of("a", "b", "c"))));
            assertEquals(List.of(fatal ? read : scan), List.of(expected.getSuppressed()));
            verify(first).free();
        }

        @ParameterizedTest
        @ValueSource(classes = { Object[].class, List.class, Map.class, TreeMap.class })
        void aPartiallyReadRowCanShareAHandleWithACompletedRow(final Class<?> type) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            final java.sql.Array shared = mock(java.sql.Array.class);
            final java.sql.SQLXML other = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("second row");
            final SQLException cleanup = new SQLException("shared");
            final ResultSet nested = mock(ResultSet.class);
            when(nested.getMetaData()).thenReturn(metadata);
            when(nested.next()).thenReturn(true, false);
            when(rs.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(2);
            when(metadata.getColumnLabel(1)).thenReturn("a");
            when(metadata.getColumnLabel(2)).thenReturn("b");
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(shared);
            when(rs.getObject(2)).thenReturn(other).thenAnswer(invocation -> {
                assertEquals(1, Jdbc.ResultExtractor.toList(Object[].class).apply(nested).size());
                throw read;
            });
            doThrow(cleanup).when(shared).free();

            assertSame(read, assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toList(type).apply(rs)));
            verify(shared).free();
            verify(other).free();
            assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
        }

        @ParameterizedTest
        @ValueSource(classes = { Object[].class, List.class, Map.class, TreeMap.class })
        void aRepeatedHandleIsFreedOnceWhenReadingOrInsertingAColumnFails(final Class<?> target) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array shared = mock(java.sql.Array.class);
            final SQLException read = new SQLException("read");
            final SQLException cleanup = new SQLException("free");
            when(rs.getObject(1)).thenReturn(shared);
            when(rs.getObject(2)).thenReturn(shared);
            when(rs.getObject(3)).thenThrow(read);
            doThrow(cleanup).when(shared).free();
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(target);

            final Throwable thrown;
            if (target == TreeMap.class) {
                thrown = assertThrows(NullPointerException.class, () -> mapper.apply(rs, Arrays.asList("a", null)));
            } else {
                thrown = assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c")));
                assertSame(read, thrown);
            }
            verify(shared).free();
            assertEquals(List.of(cleanup), List.of(thrown.getSuppressed()));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void failedMapInspectionReleasesBothDisplacedAndRetainedHandles(final boolean readFails) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSet displaced = mock(ResultSet.class);
            final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
            final SQLException read = new SQLException("third column");
            when(rs.getObject(1)).thenReturn(displaced);
            when(rs.getObject(2)).thenReturn(retained);
            when(rs.getObject(3)).thenThrow(read);
            final IllegalStateException failure = new IllegalStateException("values");
            final AtomicInteger scans = new AtomicInteger();
            final Map<String, Object> row = new HashMap<>() {
                @Override
                public Collection<Object> values() {
                    scans.incrementAndGet();
                    throw failure;
                }
            };
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

            final Throwable expected = readFails ? read : failure;
            final List<String> labels = readFails ? List.of("same", "same", "third") : List.of("same", "same");
            assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, labels)));
            assertEquals(1, scans.get());
            assertEquals(readFails ? List.of(failure) : List.of(), List.of(expected.getSuppressed()));
            verify(displaced).close();
            verify(retained).free();
        }

        @Test
        void rejectedMapKeyReleasesBothEarlierCellsAndThePendingValue() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.Array first = mock(java.sql.Array.class);
            final java.sql.SQLXML rejected = mock(java.sql.SQLXML.class);
            when(rs.getObject(1)).thenReturn(first);
            when(rs.getObject(2)).thenReturn(rejected);
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(TreeMap.class);

            assertThrows(NullPointerException.class, () -> mapper.apply(rs, Arrays.asList("key", null)));
            verify(first).free();
            verify(rejected).free();
        }

        @Test
        void aRepeatedReferenceSurvivesAKeyCollision() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
            when(rs.getObject(1)).thenReturn(retained);
            when(rs.getObject(2)).thenReturn(retained);
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);

            assertEquals(Map.of("item", retained), mapper.apply(rs, List.of("item", "item")));
            verify(retained, never()).free();
            retained.free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void mapKeysAndLayoutUseOneLabelSnapshot(final boolean builder) throws SQLException {
            final Jdbc.BiRowMapper<?> mapper = builder ? Jdbc.BiRowMapper.builder(JdbcUtil::getColumnValue).to(Map.class) : Jdbc.BiRowMapper.to(Map.class);
            final CountingLabels labels = new CountingLabels("id", "name");
            final ResultSet first = mock(ResultSet.class);
            when(first.getObject(1)).thenReturn(1, 2);
            when(first.getObject(2)).thenReturn("one", "two");

            assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(first, labels));
            assertEquals(Map.of("id", 2, "name", "two"), mapper.apply(first, labels));
            assertEquals(labels.size(), labels.reads, "Copy each label once when the layout is first bound");

            final ResultSet second = mock(ResultSet.class);
            when(second.getObject(1)).thenReturn(3);
            when(second.getObject(2)).thenReturn("three");
            labels.names[0] = "number";
            assertEquals(Map.of("number", 3, "name", "three"), mapper.apply(second, labels));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void beanMapper_readsEachLabelOnceWhenBindingAFlatLayout(final boolean prefixed) throws SQLException {
            final Jdbc.BiRowMapper<SnapshotPayload> mapper = prefixed ? Jdbc.BiRowMapper.to(SnapshotPayload.class, Map.of("p", "value"))
                    : Jdbc.BiRowMapper.to(SnapshotPayload.class);
            final CountingLabels labels = new CountingLabels("value");
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn("one", "two");

            assertEquals(new SnapshotPayload("one"), mapper.apply(rs, labels));
            assertEquals(new SnapshotPayload("two"), mapper.apply(rs, labels));
            assertEquals(1, labels.reads);
        }

        @Test
        void nestedMappingDuringLabelComparisonCannotReplaceTheOuterLayout() throws SQLException {
            final Jdbc.BiRowMapper<SnapshotEnvelope> mapper = Jdbc.BiRowMapper.to(SnapshotEnvelope.class, Map.of("p", "payload"));
            final ResultSet outer = mock(ResultSet.class);
            final ResultSet inner = mock(ResultSet.class);
            when(outer.getObject(1)).thenReturn("first", "second", "third");
            when(inner.getObject(1)).thenReturn("nested");
            final var labels = new AbstractList<String>() {
                boolean reenter;

                @Override
                public int size() {
                    if (reenter) {
                        reenter = false;
                        try {
                            assertEquals("nested", mapper.apply(inner, List.of("p.value")).payload.value);
                        } catch (final SQLException e) {
                            throw new AssertionError(e);
                        }
                    }
                    return 1;
                }

                @Override
                public String get(final int index) {
                    return "key";
                }
            };

            assertEquals("first", mapper.apply(outer, List.of("key")).key);
            labels.reenter = true;
            assertEquals("second", mapper.apply(outer, labels).key);
            labels.reenter = true;
            assertEquals("third", mapper.apply(outer, labels).key);
        }

        @Test
        void beanMapper_nestedReadKeepsOuterPropertyPathsWhenTheInnerLayoutIsFlat() throws SQLException {
            final Jdbc.BiRowMapper<SnapshotEnvelope> mapper = Jdbc.BiRowMapper.to(SnapshotEnvelope.class, Map.of("p", "payload"));
            final ResultSet outer = mock(ResultSet.class);
            final ResultSet inner = mock(ResultSet.class);
            when(inner.getObject(1)).thenReturn("inner");
            when(outer.getObject(1)).thenAnswer(call -> {
                assertEquals("inner", mapper.apply(inner, List.of("key")).key);
                return "outer";
            });
            when(outer.getObject(2)).thenReturn("body");

            final SnapshotEnvelope result = mapper.apply(outer, List.of("key", "p.value"));
            assertEquals("outer", result.key);
            assertEquals("body", result.payload.value);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void metadataFailureReleasesPreviousRowAndAllowsRetry(final boolean typed) throws SQLException {
            final Jdbc.RowMapper<DisposableObjArray> mapper = typed ? Jdbc.RowMapper.toDisposableObjArray(SnapshotPayload.class)
                    : Jdbc.RowMapper.toDisposableObjArray();
            final ResultSet first = mock(ResultSet.class);
            final ResultSet second = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            final SQLException failure = new SQLException("cannot read the new result layout");
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("value");
            when(first.getMetaData()).thenReturn(metadata);
            when(second.getMetaData()).thenThrow(failure).thenReturn(metadata);
            final Object payload = new Object();
            when(first.getObject(1)).thenReturn(payload);
            when(second.getObject(1)).thenReturn("next");

            final DisposableObjArray view = mapper.apply(first);
            assertSame(payload, view.get(0));
            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(second)));
            assertNull(view.get(0));
            assertEquals("next", mapper.apply(second).get(0));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void toDisposableObjArray_unreadableLabels_clearBufferAndRecover(final boolean typed) throws SQLException {
            final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(SnapshotPayload.class)
                    : Jdbc.BiRowMapper.toDisposableObjArray();
            final ResultSet rs = mock(ResultSet.class);
            final List<String> labels = List.of("value");
            final Object payload = new Object();
            when(rs.getObject(1)).thenReturn(payload, "next");
            final IllegalStateException failure = new IllegalStateException("cannot read the new layout");
            final List<String> unreadable = new AbstractList<>() {
                @Override
                public String get(final int index) {
                    throw failure;
                }

                @Override
                public int size() {
                    throw failure;
                }
            };

            final DisposableObjArray view = mapper.apply(rs, labels);
            assertSame(payload, view.get(0));
            assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, unreadable)));
            assertNull(view.get(0));
            assertEquals("next", mapper.apply(rs, labels).get(0));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nestedMappingDuringAColumnReadKeepsTheOuterLayout(final boolean typed) throws SQLException {
            final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(SnapshotPayload.class)
                    : Jdbc.BiRowMapper.toDisposableObjArray();
            final ResultSet outer = mock(ResultSet.class);
            final ResultSet inner = mock(ResultSet.class);
            final List<String> labels = List.of("value", "other");
            when(inner.getObject(1)).thenReturn("inner");
            when(outer.getObject(1)).thenAnswer(call -> {
                assertEquals(List.of("inner"), mapper.apply(inner, List.of("value")).toList());
                return "first";
            }).thenReturn("next");
            when(outer.getObject(2)).thenReturn("second", "again");

            final DisposableObjArray view = mapper.apply(outer, labels);
            assertEquals(List.of("first", "second"), view.toList());
            assertSame(view, mapper.apply(outer, labels));
            assertEquals(List.of("next", "again"), view.toList());
        }

        private static final class CountingLabels extends AbstractList<String> {
            private final String[] names;
            private int reads;

            CountingLabels(final String... names) {
                this.names = names;
            }

            @Override
            public String get(final int index) {
                reads++;
                return names[index];
            }

            @Override
            public int size() {
                return names.length;
            }
        }
    }

    // Nested callback reuse tests

    @Nested
    class NestedCallbackReuseTests {
        private static final List<String> LABELS = List.of("first", "second");
        private static final List<String> SHORT_LABELS = List.of("first");

        enum Factory {
            MAPPER, TYPED_MAPPER, BI_MAPPER, TYPED_BI_MAPPER, CONSUMER, TYPED_CONSUMER, BI_CONSUMER, TYPED_BI_CONSUMER, FINISHER, LABEL_FINISHER, CONVERTED_MAP;

            boolean suppliesLabels() {
                return switch (this) {
                    case BI_MAPPER, TYPED_BI_MAPPER, BI_CONSUMER, TYPED_BI_CONSUMER, CONVERTED_MAP -> true;
                    default -> false;
                };
            }
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void walkingInnerResultsReusesOneNestedInstanceAndKeepsTheOuterRow(final Factory factory) throws SQLException {
            final List<Delivered> delivered = new ArrayList<>();
            final AtomicInteger conversions = new AtomicInteger();
            final Callback callback = callback(factory, delivered, conversions);
            final FakeResult inner = new FakeResult(LABELS, new Object[][] { { "a1", "b1" }, { "a2", "b2" }, { "a3", "b3" } });
            final FakeResult shorter = new FakeResult(SHORT_LABELS, new Object[][] { { "c1" }, { "c2" } });
            final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
            outer.onFirstColumn = () -> {
                walk(callback, inner);
                walk(callback, shorter);
            };

            callback.invoke(outer);

            assertEquals(6, delivered.size(), factory.name());
            assertEquals(List.of("a1", "b1"), delivered.get(0).values);
            assertEquals(List.of("a2", "b2"), delivered.get(1).values);
            assertEquals(List.of("a3", "b3"), delivered.get(2).values);
            assertEquals(List.of("c1"), delivered.get(3).values);
            assertEquals(List.of("c2"), delivered.get(4).values);
            assertEquals(List.of("outer", "payload"), delivered.get(5).values);

            assertSame(delivered.get(0).row, delivered.get(1).row, factory.name());
            assertSame(delivered.get(0).row, delivered.get(2).row, factory.name());
            assertSame(delivered.get(3).row, delivered.get(4).row, factory.name());
            assertNotSame(delivered.get(0).row, delivered.get(5).row, factory.name());
            assertEquals(factory.suppliesLabels() ? 0 : 1, inner.metadataReads, factory.name());
            assertEquals(factory.suppliesLabels() ? 0 : 1, shorter.metadataReads, factory.name());

            if (factory == Factory.CONVERTED_MAP) {
                assertEquals(5, conversions.get());
            }
        }

        @ParameterizedTest
        @EnumSource(Factory.class)
        void deeperNestingKeepsEveryEnclosingRow(final Factory factory) throws SQLException {
            final List<Delivered> delivered = new ArrayList<>();
            final Callback callback = callback(factory, delivered, new AtomicInteger());
            final FakeResult innermost = new FakeResult(LABELS, new Object[][] { { "x1", "y1" }, { "x2", "y2" } });
            final FakeResult inner = new FakeResult(LABELS, new Object[][] { { "a1", "b1" }, { "a2", "b2" } });
            final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
            inner.onFirstColumn = () -> walk(callback, innermost);
            outer.onFirstColumn = () -> walk(callback, inner);

            callback.invoke(outer);

            final List<List<Object>> values = delivered.stream().map(Delivered::values).toList();
            assertEquals(List.of(List.of("x1", "y1"), List.of("x2", "y2"), List.of("a1", "b1"), List.of("x1", "y1"), List.of("x2", "y2"), List.of("a2", "b2"),
                    List.of("outer", "payload")), values, factory.name());
            assertSame(delivered.get(0).row, delivered.get(3).row, factory.name());
            assertSame(delivered.get(2).row, delivered.get(5).row, factory.name());
            assertNotSame(delivered.get(0).row, delivered.get(2).row, factory.name());
            assertNotSame(delivered.get(2).row, delivered.get(6).row, factory.name());
            assertEquals(factory.suppliesLabels() ? 0 : 1, innermost.metadataReads, factory.name());
        }

        @Test
        void nullArgumentAfterASuccessfulCallKeepsThePreviousRow() throws SQLException {
            final List<Throwables.Function<ResultSet, DisposableObjArray, SQLException>> singleArg = List.of(Jdbc.RowMapper.toDisposableObjArray(),
                    Jdbc.RowMapper.toDisposableObjArray(NestedCallbackRow.class));

            for (final Throwables.Function<ResultSet, DisposableObjArray, SQLException> mapper : singleArg) {
                final DisposableObjArray row = mapper.apply(new FakeResult(LABELS, new Object[][] { { "a", "b" } }).rs);

                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> mapper.apply(null));
                assertEquals("'rs' cannot be null", e.getMessage());
                assertEquals(List.of("a", "b"), row.toList());
            }

            for (final Jdbc.BiRowMapper<DisposableObjArray> mapper : List.of(Jdbc.BiRowMapper.toDisposableObjArray(),
                    Jdbc.BiRowMapper.toDisposableObjArray(NestedCallbackRow.class))) {
                final FakeResult result = new FakeResult(LABELS, new Object[][] { { "a", "b" } });
                final DisposableObjArray row = mapper.apply(result.rs, LABELS);

                assertEquals("'rs' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(null, LABELS)).getMessage());
                assertEquals(List.of("a", "b"), row.toList());
                assertEquals("'columnLabels' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(result.rs, null)).getMessage());
                assertEquals(List.of("a", "b"), row.toList());
                assertEquals("'rs' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(null, null)).getMessage());
                assertEquals(List.of("a", "b"), row.toList());
            }
        }

        @ParameterizedTest
        @EnumSource(value = Factory.class, names = { "CONSUMER", "TYPED_CONSUMER", "BI_CONSUMER", "TYPED_BI_CONSUMER", "FINISHER", "LABEL_FINISHER" })
        void nullArgumentFromInsideTheCallbackKeepsTheOuterRow(final Factory factory) throws SQLException {
            final List<Delivered> delivered = new ArrayList<>();
            final Callback callback = callback(factory, delivered, new AtomicInteger());
            final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
            outer.onFirstColumn = () -> assertThrows(IllegalArgumentException.class, () -> callback.action.apply(null));

            callback.invoke(outer);

            assertEquals(1, delivered.size(), factory.name());
            assertEquals(List.of("outer", "payload"), delivered.get(0).values, factory.name());
        }

        private static void walk(final Callback callback, final FakeResult result) throws SQLException {
            for (int i = 0; i < result.rows.length; i++) {
                result.row = i;
                callback.invoke(result);
            }
        }

        private static Callback callback(final Factory factory, final List<Delivered> delivered, final AtomicInteger conversions) {
            return switch (factory) {
                case MAPPER -> viewMapper(Jdbc.RowMapper.toDisposableObjArray(), delivered);
                case TYPED_MAPPER -> viewMapper(Jdbc.RowMapper.toDisposableObjArray(NestedCallbackRow.class), delivered);
                case BI_MAPPER -> viewBiMapper(Jdbc.BiRowMapper.toDisposableObjArray(), delivered);
                case TYPED_BI_MAPPER -> viewBiMapper(Jdbc.BiRowMapper.toDisposableObjArray(NestedCallbackRow.class), delivered);
                case CONSUMER -> {
                    final Jdbc.RowConsumer consumer = Jdbc.RowConsumer.forDisposableObjArray(row -> delivered.add(Delivered.of(row)));
                    yield new Callback(r -> {
                        consumer.accept(rs(r));
                        return null;
                    });
                }
                case TYPED_CONSUMER -> {
                    final Jdbc.RowConsumer consumer = Jdbc.RowConsumer.forDisposableObjArray(NestedCallbackRow.class, row -> delivered.add(Delivered.of(row)));
                    yield new Callback(r -> {
                        consumer.accept(rs(r));
                        return null;
                    });
                }
                case BI_CONSUMER -> {
                    final Jdbc.BiRowConsumer consumer = Jdbc.BiRowConsumer.forDisposableObjArray((labels, row) -> delivered.add(Delivered.of(row)));
                    yield new Callback(r -> {
                        consumer.accept(rs(r), r == null ? LABELS : r.labels);
                        return null;
                    });
                }
                case TYPED_BI_CONSUMER -> {
                    final Jdbc.BiRowConsumer consumer = Jdbc.BiRowConsumer.forDisposableObjArray(NestedCallbackRow.class,
                            (labels, row) -> delivered.add(Delivered.of(row)));
                    yield new Callback(r -> {
                        consumer.accept(rs(r), r == null ? LABELS : r.labels);
                        return null;
                    });
                }
                case FINISHER -> {
                    final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().to(row -> {
                        delivered.add(Delivered.of(row));
                        return row.toList();
                    });
                    yield new Callback(r -> mapper.apply(rs(r)));
                }
                case LABEL_FINISHER -> {
                    final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().to((labels, row) -> {
                        assertEquals(labels.size(), row.length());
                        delivered.add(Delivered.of(row));
                        return row.toList();
                    });
                    yield new Callback(r -> mapper.apply(rs(r)));
                }
                case CONVERTED_MAP -> {
                    final Jdbc.RowExtractor extractor = (rs, row) -> {
                        for (int i = 0; i < row.length; i++) {
                            row[i] = rs.getObject(i + 1);
                        }
                        delivered.add(new Delivered(row, Arrays.asList(row.clone())));
                    };
                    final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor, label -> {
                        conversions.incrementAndGet();
                        return label;
                    }, size -> new LinkedHashMap<>());
                    yield new Callback(r -> mapper.apply(rs(r), r == null ? LABELS : r.labels));
                }
            };
        }

        private static Callback viewMapper(final Jdbc.RowMapper<DisposableObjArray> mapper, final List<Delivered> delivered) {
            return new Callback(r -> {
                final DisposableObjArray row = mapper.apply(rs(r));
                delivered.add(Delivered.of(row));
                return row;
            });
        }

        private static Callback viewBiMapper(final Jdbc.BiRowMapper<DisposableObjArray> mapper, final List<Delivered> delivered) {
            return new Callback(r -> {
                final DisposableObjArray row = mapper.apply(rs(r), r == null ? LABELS : r.labels);
                delivered.add(Delivered.of(row));
                return row;
            });
        }

        private static ResultSet rs(final FakeResult result) {
            return result == null ? null : result.rs;
        }

        private record Callback(Throwables.Function<FakeResult, Object, SQLException> action) {
            Object invoke(final FakeResult result) throws SQLException {
                return action.apply(result);
            }
        }

        private record Delivered(Object row, List<Object> values) {
            static Delivered of(final DisposableObjArray row) {
                return new Delivered(row, row.toList());
            }
        }

        private static final class FakeResult {
            final List<String> labels;
            final Object[][] rows;
            final ResultSet rs;
            int row;
            int metadataReads;
            Throwables.Runnable<SQLException> onFirstColumn;

            FakeResult(final List<String> labels, final Object[][] rows) {
                this.labels = labels;
                this.rows = rows;

                final ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(JdbcRowMappingTest.class.getClassLoader(),
                        new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> switch (method.getName()) {
                            case "getColumnCount" -> labels.size();
                            case "getColumnLabel", "getColumnName" -> labels.get((int) args[0] - 1);
                            default -> throw new UnsupportedOperationException(method.getName());
                        });

                this.rs = (ResultSet) Proxy.newProxyInstance(JdbcRowMappingTest.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getMetaData" -> {
                                metadataReads++;
                                yield metadata;
                            }
                            case "getObject", "getString" -> {
                                final int index = (int) args[0];
                                if (index == 1 && onFirstColumn != null) {
                                    onFirstColumn.run();
                                }
                                yield rows[row][index - 1];
                            }
                            case "wasNull" -> false;
                            case "toString" -> "NestedCallbackResultSet" + labels;
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
            }
        }
    }
}
