package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.N;

class JdbcColumnAccessTest extends JdbcTestSupport {

    // ColumnGetter tests

    @Test
    public void testColumnGetterPredefined() throws SQLException {
        when(mockResultSet.getBoolean(1)).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("test");
        when(mockResultSet.getInt(1)).thenReturn(42);

        assertEquals(true, Jdbc.ColumnGetter.GET_BOOLEAN.get(mockResultSet, 1));
        assertEquals("test", Jdbc.ColumnGetter.GET_STRING.get(mockResultSet, 1));
        assertEquals(42, Jdbc.ColumnGetter.GET_INT.get(mockResultSet, 1));
    }

    @Test
    public void testColumnGetterGet() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("test");
        when(mockResultSet.getObject(1)).thenReturn(42);

        Jdbc.ColumnGetter<String> stringGetter = Jdbc.ColumnGetter.forType(String.class);
        Jdbc.ColumnGetter<Integer> intGetter = Jdbc.ColumnGetter.forType(Integer.class);

        assertEquals("test", stringGetter.get(mockResultSet, 1));
        assertEquals(42, intGetter.get(mockResultSet, 1));
    }

    @Test
    public void testColumnGetterGet_WrapperTypes_PreserveSqlNull() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(null);

        assertNull(Jdbc.ColumnGetter.forType(Boolean.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Byte.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Short.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Integer.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Long.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Float.class).get(mockResultSet, 1));
        assertNull(Jdbc.ColumnGetter.forType(Double.class).get(mockResultSet, 1));
        verify(mockResultSet, never()).getShort(1);
        verify(mockResultSet, never()).wasNull();

        assertSame(Jdbc.ColumnGetter.GET_INT, Jdbc.ColumnGetter.forType(int.class));
        assertSame(Jdbc.ColumnGetter.GET_BOOLEAN, Jdbc.ColumnGetter.forType(boolean.class));
        assertSame(Jdbc.ColumnGetter.GET_LONG, Jdbc.ColumnGetter.forType(long.class));
    }

    @Tag("2025")
    @Test
    public void testColumnGetterGet_NullType_ThrowsIAE() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ColumnGetter.forType((Type<?>) null));
    }

    @Test
    public void testJdbcGetterMethodReferencesRetainTheirNullReceiverContract() {
        assertThrows(NullPointerException.class, () -> Jdbc.ColumnGetter.GET_INT.get(null, 1));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ColumnGetter.GET_OBJECT.get(null, 1));
    }

    @Test
    public void testTypedColumnBuildersValidateColumnBeforeType() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Jdbc.RowMapper.builder().getObject(0, null)).getMessage().contains("columnIndex"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Jdbc.RowExtractor.builder().getObject(0, null)).getMessage().contains("columnIndex"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.builder().getObject(null, null)).getMessage().contains("columnName"));
    }

    @Test
    public void testInvalidColumnIndex() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.RowMapper.builder().getInt(0));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.RowMapper.builder().get(0, Jdbc.ColumnGetter.GET_INT));
    }

    // Type reader identity tests

    @Test
    void equalTypesRetainTheirOwnJdbcConversions() throws SQLException {
        final Type<String> first = new PrefixedString("first:");
        final Type<String> second = new PrefixedString("second:");
        assertEquals(first, second, "AbstractType equality does not include conversion settings");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("one");
        when(rs.getString(2)).thenReturn("two");

        final Jdbc.ColumnGetter<String> getter = Jdbc.ColumnGetter.forType(first);
        final Jdbc.RowMapper<String> mapper = Jdbc.Columns.ColumnOne.get(first);
        assertEquals("first:two", getter.get(rs, 2));
        assertEquals("first:one", mapper.apply(rs));
        assertEquals("second:two", Jdbc.ColumnGetter.forType(second).get(rs, 2));
        assertEquals("second:one", Jdbc.Columns.ColumnOne.get(second).apply(rs));
        assertSame(getter, Jdbc.ColumnGetter.forType(first));
        assertSame(mapper, Jdbc.Columns.ColumnOne.get(first));
    }

    @Test
    void standardGetterDoesNotOverrideCustomStringReader() throws SQLException {
        final Type<String> custom = new PrefixedString("converted:");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("value");

        assertSame(Jdbc.ColumnGetter.GET_STRING, Jdbc.ColumnGetter.forType(String.class));
        final Jdbc.ColumnGetter<String> getter = Jdbc.ColumnGetter.forType(custom);
        assertNotSame(Jdbc.ColumnGetter.GET_STRING, getter);
        assertEquals("converted:value", getter.get(rs, 1));
    }

    @Test
    void columnGetterReusesTheReaderPublishedWhileWaitingForTheCacheLock() throws Exception {
        final Type<String> type = new PrefixedString("shared:");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("value");
        final var pool = Jdbc.class.getDeclaredField("COLUMN_GETTER_POOL");
        pool.setAccessible(true);

        final var lookup = new FutureTask<>(() -> Jdbc.ColumnGetter.forType(type));
        final Thread waiting = new Thread(lookup, "column-getter-lookup");
        final Jdbc.ColumnGetter<String> first;
        try {
            synchronized (pool.get(null)) {
                waiting.start();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (waiting.isAlive() && waiting.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals(Thread.State.BLOCKED, waiting.getState());
                first = Jdbc.ColumnGetter.forType(type);
            }

            assertSame(first, lookup.get(5, TimeUnit.SECONDS));
            assertEquals("shared:value", first.get(rs, 1));
        } finally {
            lookup.cancel(true);
            waiting.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    // Columns.ColumnOne getters & setters

    @Test
    public void testColumnOneGetters() throws SQLException {
        when(mockResultSet.getBoolean(1)).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("test");
        when(mockResultSet.getInt(1)).thenReturn(42);
        when(mockResultSet.getTimestamp(1)).thenReturn(new Timestamp(System.currentTimeMillis()));

        assertEquals(true, Jdbc.Columns.ColumnOne.GET_BOOLEAN.apply(mockResultSet));
        assertEquals("test", Jdbc.Columns.ColumnOne.GET_STRING.apply(mockResultSet));
        assertEquals(42, Jdbc.Columns.ColumnOne.GET_INT.apply(mockResultSet));
        assertNotNull(Jdbc.Columns.ColumnOne.GET_TIMESTAMP.apply(mockResultSet));
    }

    @Test
    public void testColumnOneRemainingGetters() throws SQLException {
        when(mockResultSet.getByte(1)).thenReturn((byte) 7);
        when(mockResultSet.getShort(1)).thenReturn((short) 200);
        when(mockResultSet.getLong(1)).thenReturn(9999L);
        when(mockResultSet.getFloat(1)).thenReturn(1.5f);
        when(mockResultSet.getDouble(1)).thenReturn(3.14);
        when(mockResultSet.getBigDecimal(1)).thenReturn(new BigDecimal("12.34"));
        when(mockResultSet.getDate(1)).thenReturn(new Date(0L));
        when(mockResultSet.getTime(1)).thenReturn(new Time(0L));
        when(mockResultSet.getBytes(1)).thenReturn(new byte[] { 1, 2 });

        assertEquals((byte) 7, Jdbc.Columns.ColumnOne.GET_BYTE.apply(mockResultSet));
        assertEquals((short) 200, Jdbc.Columns.ColumnOne.GET_SHORT.apply(mockResultSet));
        assertEquals(9999L, Jdbc.Columns.ColumnOne.GET_LONG.apply(mockResultSet));
        assertEquals(1.5f, Jdbc.Columns.ColumnOne.GET_FLOAT.apply(mockResultSet));
        assertEquals(3.14, Jdbc.Columns.ColumnOne.GET_DOUBLE.apply(mockResultSet));
        assertEquals(new BigDecimal("12.34"), Jdbc.Columns.ColumnOne.GET_BIG_DECIMAL.apply(mockResultSet));
        assertNotNull(Jdbc.Columns.ColumnOne.GET_DATE.apply(mockResultSet));
        assertNotNull(Jdbc.Columns.ColumnOne.GET_TIME.apply(mockResultSet));
        assertEquals(2, Jdbc.Columns.ColumnOne.GET_BYTES.apply(mockResultSet).length);
    }

    @Test
    public void testColumnOneStreamGetters() throws SQLException {
        final InputStream binaryStream = new ByteArrayInputStream(new byte[0]);
        final Reader charStream = new StringReader("text");
        final java.sql.Blob blob = mock(java.sql.Blob.class);
        final java.sql.Clob clob = mock(java.sql.Clob.class);

        when(mockResultSet.getBinaryStream(1)).thenReturn(binaryStream);
        when(mockResultSet.getCharacterStream(1)).thenReturn(charStream);
        when(mockResultSet.getBlob(1)).thenReturn(blob);
        when(mockResultSet.getClob(1)).thenReturn(clob);

        assertSame(binaryStream, Jdbc.Columns.ColumnOne.GET_BINARY_STREAM.apply(mockResultSet));
        assertSame(charStream, Jdbc.Columns.ColumnOne.GET_CHARACTER_STREAM.apply(mockResultSet));
        assertSame(blob, Jdbc.Columns.ColumnOne.GET_BLOB.apply(mockResultSet));
        assertSame(clob, Jdbc.Columns.ColumnOne.GET_CLOB.apply(mockResultSet));
    }

    @Test
    public void testColumnOneGet() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("test");
        when(mockResultSet.getObject(1)).thenReturn(42);

        Jdbc.RowMapper<String> stringMapper = Jdbc.Columns.ColumnOne.get(String.class);
        Jdbc.RowMapper<Integer> intMapper = Jdbc.Columns.ColumnOne.get(Integer.class);

        assertEquals("test", stringMapper.apply(mockResultSet));
        assertEquals(42, intMapper.apply(mockResultSet));
    }

    @Test
    void columnOneStandardMappersFastPathExcludesWrappersAndObject() throws SQLException {
        assertSame(ColumnOne.GET_BOOLEAN, ColumnOne.get(boolean.class));
        assertSame(ColumnOne.GET_BYTE, ColumnOne.get(byte.class));
        assertSame(ColumnOne.GET_SHORT, ColumnOne.get(short.class));
        assertSame(ColumnOne.GET_INT, ColumnOne.get(int.class));
        assertSame(ColumnOne.GET_LONG, ColumnOne.get(long.class));
        assertSame(ColumnOne.GET_FLOAT, ColumnOne.get(float.class));
        assertSame(ColumnOne.GET_DOUBLE, ColumnOne.get(double.class));
        assertSame(ColumnOne.GET_BIG_DECIMAL, ColumnOne.get(BigDecimal.class));
        assertSame(ColumnOne.GET_STRING, ColumnOne.get(String.class));
        assertSame(ColumnOne.GET_DATE, ColumnOne.get(Date.class));
        assertSame(ColumnOne.GET_TIME, ColumnOne.get(Time.class));
        assertSame(ColumnOne.GET_TIMESTAMP, ColumnOne.get(Timestamp.class));

        assertNotSame(ColumnOne.GET_INT, ColumnOne.get(Integer.class));
        assertNotSame(ColumnOne.GET_BOOLEAN, ColumnOne.get(Boolean.class));
        assertNotSame(ColumnOne.GET_OBJECT, ColumnOne.get(Object.class));

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getInt(1)).thenReturn(0);
        when(rs.getObject(1)).thenReturn(null);
        final RowMapper<Integer> wrapperInt = ColumnOne.get(Integer.class);
        final RowMapper<Integer> primitiveInt = ColumnOne.get(int.class);
        assertNull(wrapperInt.apply(rs));
        assertEquals(0, primitiveInt.apply(rs));
    }

    @Test
    public void testColumnOneGetByTypeReturnsSingleInstanceUnderConcurrentFirstAccess() throws Exception {
        final String[] freshTypeNames = { "List<Integer>", "Set<Long>", "Map<String, Integer>", "List<Double>", "Set<Short>", "Map<Long, String>" };
        final int threadCount = 8;
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount);

        try {
            for (final String typeName : freshTypeNames) {
                final Type<?> type = N.typeOf(typeName);
                final java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(threadCount);
                final List<java.util.concurrent.Future<Jdbc.RowMapper<Object>>> futures = new ArrayList<>(threadCount);

                for (int i = 0; i < threadCount; i++) {
                    futures.add(executor.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return Jdbc.Columns.ColumnOne.get(type);
                    }));
                }

                final Jdbc.RowMapper<Object> first = futures.get(0).get(10, TimeUnit.SECONDS);
                assertNotNull(first);

                for (final java.util.concurrent.Future<Jdbc.RowMapper<Object>> future : futures) {
                    assertSame(first, future.get(10, TimeUnit.SECONDS));
                }

                assertSame(first, Jdbc.Columns.ColumnOne.get(type));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testColumnOneFactoriesRejectNullTypes() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.Columns.ColumnOne.get((Class<Object>) null));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.Columns.ColumnOne.get((Type<Object>) null));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.Columns.ColumnOne.set((Class<Object>) null));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.Columns.ColumnOne.set((Type<Object>) null));
    }

    @Test
    public void testColumnOneGetObject() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("test");

        Jdbc.RowMapper<Object> mapper = Jdbc.Columns.ColumnOne.getObject();
        assertEquals("test", mapper.apply(mockResultSet));
    }

    @Test
    public void testColumnOneReadJson() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("{\"id\":1,\"name\":\"John\",\"age\":25}");

        Jdbc.RowMapper<TestEntity> mapper = Jdbc.Columns.ColumnOne.readJson(TestEntity.class);
        TestEntity result = mapper.apply(mockResultSet);

        assertNotNull(result);
        assertEquals(1L, result.getId().longValue());
        assertEquals("John", result.getName());
        assertEquals(25, result.getAge().intValue());
    }

    @Test
    public void testColumnOneReadXml() throws SQLException {
        String xml = "<TestEntity><id>1</id><name>John</name><age>25</age></TestEntity>";
        when(mockResultSet.getString(1)).thenReturn(xml);

        Jdbc.RowMapper<TestEntity> mapper = Jdbc.Columns.ColumnOne.readXml(TestEntity.class);
        TestEntity result = mapper.apply(mockResultSet);

        assertNotNull(result);
        assertEquals(1L, result.getId().longValue());
        assertEquals("John", result.getName());
        assertEquals(25, result.getAge().intValue());
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Test
    public void testColumnOneSetters() throws SQLException {
        final Date sqlDate = new Date(0L);
        final Time sqlTime = new Time(0L);
        final Timestamp sqlTimestamp = new Timestamp(0L);
        final java.util.Date juDate = new java.util.Date(0L);
        final byte[] bytes = new byte[] { 1 };
        final java.sql.Blob blob = mock(java.sql.Blob.class);
        final java.sql.Clob clob = mock(java.sql.Clob.class);

        Jdbc.Columns.ColumnOne.SET_BOOLEAN.accept(mockAbstractQuery, true);
        Jdbc.Columns.ColumnOne.SET_BYTE.accept(mockAbstractQuery, (byte) 1);
        Jdbc.Columns.ColumnOne.SET_SHORT.accept(mockAbstractQuery, (short) 2);
        Jdbc.Columns.ColumnOne.SET_INT.accept(mockAbstractQuery, 3);
        Jdbc.Columns.ColumnOne.SET_LONG.accept(mockAbstractQuery, 4L);
        Jdbc.Columns.ColumnOne.SET_FLOAT.accept(mockAbstractQuery, 5.0f);
        Jdbc.Columns.ColumnOne.SET_DOUBLE.accept(mockAbstractQuery, 6.0);
        Jdbc.Columns.ColumnOne.SET_BIG_DECIMAL.accept(mockAbstractQuery, new BigDecimal("7"));
        Jdbc.Columns.ColumnOne.SET_STRING.accept(mockAbstractQuery, "eight");
        Jdbc.Columns.ColumnOne.SET_DATE.accept(mockAbstractQuery, sqlDate);
        Jdbc.Columns.ColumnOne.SET_TIME.accept(mockAbstractQuery, sqlTime);
        Jdbc.Columns.ColumnOne.SET_TIMESTAMP.accept(mockAbstractQuery, sqlTimestamp);
        Jdbc.Columns.ColumnOne.SET_JU_DATE.accept(mockAbstractQuery, juDate);
        Jdbc.Columns.ColumnOne.SET_JU_TIME.accept(mockAbstractQuery, juDate);
        Jdbc.Columns.ColumnOne.SET_JU_TIMESTAMP.accept(mockAbstractQuery, juDate);
        Jdbc.Columns.ColumnOne.SET_BYTES.accept(mockAbstractQuery, bytes);
        Jdbc.Columns.ColumnOne.SET_BLOB.accept(mockAbstractQuery, blob);
        Jdbc.Columns.ColumnOne.SET_CLOB.accept(mockAbstractQuery, clob);
        Jdbc.Columns.ColumnOne.SET_OBJECT.accept(mockAbstractQuery, "obj");

        verify(mockAbstractQuery).setBoolean(1, Boolean.TRUE);
        verify(mockAbstractQuery).setByte(1, Byte.valueOf((byte) 1));
        verify(mockAbstractQuery).setShort(1, Short.valueOf((short) 2));
        verify(mockAbstractQuery).setInt(1, Integer.valueOf(3));
        verify(mockAbstractQuery).setLong(1, Long.valueOf(4L));
        verify(mockAbstractQuery).setFloat(1, Float.valueOf(5.0f));
        verify(mockAbstractQuery).setDouble(1, Double.valueOf(6.0));
        verify(mockAbstractQuery).setBigDecimal(1, new BigDecimal("7"));
        verify(mockAbstractQuery).setString(1, "eight");
        verify(mockAbstractQuery).setDate(1, sqlDate);
        verify(mockAbstractQuery).setTime(1, sqlTime);
        verify(mockAbstractQuery).setTimestamp(1, sqlTimestamp);
        verify(mockAbstractQuery).setDate(1, juDate);
        verify(mockAbstractQuery).setTime(1, juDate);
        verify(mockAbstractQuery).setTimestamp(1, juDate);
        verify(mockAbstractQuery).setBytes(1, bytes);
        verify(mockAbstractQuery).setBlob(1, blob);
        verify(mockAbstractQuery).setClob(1, clob);
        verify(mockAbstractQuery).setObject(1, "obj");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testColumnOneSetBinaryStream() throws Exception {
        InputStream is = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        Jdbc.Columns.ColumnOne.SET_BINARY_STREAM.accept(mockAbstractQuery, is);
        verify(mockAbstractQuery).setBinaryStream(1, is);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testColumnOneSetCharacterStream() throws Exception {
        Reader reader = new StringReader("test");
        Jdbc.Columns.ColumnOne.SET_CHARACTER_STREAM.accept(mockAbstractQuery, reader);
        verify(mockAbstractQuery).setCharacterStream(1, reader);
    }

    @Test
    public void testColumnOneSet_ByClass() {
        Jdbc.BiParametersSetter<AbstractQuery, String> stringSetter = Jdbc.Columns.ColumnOne.set(String.class);
        Jdbc.BiParametersSetter<AbstractQuery, Integer> intSetter = Jdbc.Columns.ColumnOne.set(Integer.class);

        assertNotNull(stringSetter);
        assertNotNull(intSetter);
    }

    @Test
    public void testColumnOneSet_ByType() throws SQLException {
        Type<String> stringType = com.landawn.abacus.type.TypeFactory.getType(String.class);
        Jdbc.BiParametersSetter<AbstractQuery, String> setter = Jdbc.Columns.ColumnOne.set(stringType);

        setter.accept(new PreparedQuery(mockPreparedStatement), "value");

        verify(mockPreparedStatement).setString(1, "value");
    }

    @Test
    public void testColumnOneSetTypeDelegatesThroughPreparedQuerySetObject() throws SQLException {
        final Type<String> stringType = Type.of(String.class);
        final Jdbc.BiParametersSetter<AbstractQuery, String> setter = Jdbc.Columns.ColumnOne.set(stringType);

        assertThrows(IllegalArgumentException.class, () -> setter.accept(null, "abc"));

        setter.accept(mockAbstractQuery, "abc");
        verify(mockAbstractQuery).setObject(1, "abc", stringType);
    }

    // Column labels & metadata probing

    @Test
    void getColumnLabelsReturnsEmptyListWhenMetaDataIsNull() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(null);

        final List<String> labels = JdbcUtil.getColumnLabels(rs);
        assertNotNull(labels);
        assertTrue(labels.isEmpty());
        verify(rs).getMetaData();
        assertEquals(0, JdbcUtil.getColumnCount(rs));
        assertEquals(-1, JdbcUtil.getColumnIndex(rs, "id"));
        assertTrue(assertThrows(SQLException.class, () -> JdbcUtil.extractResultSetToDataset(rs, 0, 1, null, null, false)).getMessage().contains("metadata"));
        verify(rs, never()).next();
    }

    @Test
    void columnProbeWithoutMetadataFailsAndClosesBothResources() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData db = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(db);
        when(db.getDatabaseProductName()).thenReturn("H2");
        when(db.getIdentifierQuoteString()).thenReturn("\"");
        when(db.getColumns(any(), any(), any(), any())).thenReturn(mock(ResultSet.class));
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        assertTrue(assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(conn, "items")).getMessage().contains("metadata"));
        verify(rs).close();
        verify(stmt).close();
    }

    // Sequential column labels traversal

    @Test
    void mapAndEntityIdReadersTraverseSequentialLabelsInOrder() throws SQLException {
        final CountingLabels labels = new CountingLabels();
        labels.addAll(List.of("id", "name", "id"));
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn("Alice");
        when(rs.getObject(3)).thenReturn(3);
        final Jdbc.RowExtractor extractor = (row, values) -> {
            for (int i = 0; i < values.length; i++) {
                values[i] = row.getObject(i + 1);
            }
        };
        final Map<String, Object> expected = Map.of("id", 3, "name", "Alice");
        assertEquals(expected, Jdbc.BiRowMapper.TO_MAP.apply(rs, labels));
        final Map<String, Object> ordered = Jdbc.BiRowMapper.TO_LINKED_HASH_MAP.apply(rs, labels);
        assertEquals(expected, ordered);
        assertEquals(List.of("id", "name"), List.copyOf(ordered.keySet()));
        assertEquals(3, Jdbc.BiRowMapper.TO_ENTITY_ID.apply(rs, labels).<Integer> get("id"));
        assertEquals(expected, Jdbc.BiRowMapper.toMap(extractor).apply(rs, labels));
        final Map<String, Object> idOnly = Map.of("id", 3);
        assertEquals(idOnly, Jdbc.BiRowMapper.toMap((key, value) -> key.equals("id"), HashMap::new).apply(rs, labels));
        assertEquals(idOnly, Jdbc.BiRowMapper.toMap(extractor, (key, value) -> key.equals("id"), HashMap::new).apply(rs, labels));
        final Function<String, String> converter = key -> "_" + key;
        final Map<String, Object> converted = Map.of("_id", 3, "_name", "Alice");
        assertEquals(converted, Jdbc.BiRowMapper.toMap(converter).apply(rs, labels));
        assertEquals(converted, Jdbc.BiRowMapper.toMap(extractor, converter, HashMap::new).apply(rs, labels));
        assertEquals(0, labels.indexedReads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void resolvesAndReusesLabelsWithoutIndexedLinkedListReads(final boolean multipleOverrides) throws SQLException {
        final CountingLabels labels = new CountingLabels();
        labels.addAll(Arrays.asList("NAME", null, "id", "name"));
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder((rs, i) -> "default").get("name", (rs, i) -> "name" + i);
        if (multipleOverrides) {
            builder.get("ID", (rs, i) -> "id" + i);
        }
        final Jdbc.BiRowMapper<Object[]> mapper = builder.to(Object[].class);
        final Object[] expected = { "name1", "default", multipleOverrides ? "id3" : "default", "name4" };
        assertArrayEquals(expected, mapper.apply(mock(ResultSet.class), labels));
        assertArrayEquals(expected, mapper.apply(mock(ResultSet.class), labels));
        assertEquals(0, labels.indexedReads, "Repeated indexed access makes resolving or comparing a linked list quadratic");
    }

    // Short wrapper vs primitive short reads

    public static class ShortBean {
        private Long id;
        private Short wrapped;
        private short primitive;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Short getWrapped() {
            return wrapped;
        }

        public void setWrapped(final Short wrapped) {
            this.wrapped = wrapped;
        }

        public short getPrimitive() {
            return primitive;
        }

        public void setPrimitive(final short primitive) {
            this.primitive = primitive;
        }
    }

    @Table("short_src")
    public static class ShortSrc {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public interface ShortSrcDao extends CrudDao<ShortSrc, Long, ShortSrcDao> {
        @Query("SELECT CAST(NULL AS SMALLINT) FROM short_src WHERE id = 1")
        Short nullValue() throws SQLException;

        @Query("SELECT CAST(-7 AS SMALLINT) FROM short_src WHERE id = 1")
        Short smallintValue() throws SQLException;

        @Query("SELECT CAST(12.5 AS DECIMAL(5, 1)) FROM short_src WHERE id = 1")
        Short decimalValue() throws SQLException;

        @Query("SELECT CAST(70000 AS INT) FROM short_src WHERE id = 1")
        Short outOfRangeValue() throws SQLException;

        @Query("SELECT TRUE FROM short_src WHERE id = 1")
        Short booleanValue() throws SQLException;
    }

    @FunctionalInterface
    private interface ShortRead {
        Short read(String expression) throws Exception;
    }

    @FunctionalInterface
    private interface RowRead<T> {
        T read(ResultSet rs) throws SQLException;
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class ShortWrapperReadTests {
        private JdbcDataSource ds;

        @BeforeAll
        void initDb() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:jdbc_short_wrapper_read;DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE short_src (id BIGINT PRIMARY KEY)");
                st.execute("INSERT INTO short_src (id) VALUES (1)");
            }
        }

        @AfterAll
        void shutdownDb() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private static String select(final String expression) {
            return "SELECT " + expression + " AS wrapped";
        }

        private static String selectPrimitive(final String expression) {
            return "SELECT " + expression + " AS primitive";
        }

        private <T> T readRow(final String sql, final RowRead<T> rowRead) throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                assertTrue(rs.next());
                return rowRead.read(rs);
            }
        }

        @SuppressWarnings("deprecation")
        private Map<String, ShortRead> wrapperReads() {
            final Map<String, ShortRead> reads = new LinkedHashMap<>();

            reads.put("ColumnGetter.forType(Short.class)", expression -> readRow(select(expression), rs -> Jdbc.ColumnGetter.forType(Short.class).get(rs, 1)));
            reads.put("getColumnValue(rs, 1, Short.class)", expression -> readRow(select(expression), rs -> JdbcUtil.getColumnValue(rs, 1, Short.class)));
            reads.put("getColumnValue(rs, label, Short.class)",
                    expression -> readRow(select(expression), rs -> JdbcUtil.getColumnValue(rs, "wrapped", Short.class)));
            reads.put("queryForSingleValue(Short.class)",
                    expression -> JdbcUtil.prepareQuery(ds, select(expression)).queryForSingleValue(Short.class).orElseThrow());
            reads.put("list(Short.class)", expression -> {
                final List<Short> values = JdbcUtil.prepareQuery(ds, select(expression)).list(Short.class);
                assertEquals(1, values.size());
                return values.get(0);
            });
            reads.put("list(bean with a Short property)", expression -> {
                final List<ShortBean> beans = JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS wrapped").list(ShortBean.class);
                assertEquals(1, beans.size());
                assertEquals(1L, beans.get(0).getId());
                return beans.get(0).getWrapped();
            });
            reads.put("findFirst(BiRowMapper.to(bean with a Short property))",
                    expression -> JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS wrapped")
                            .findFirst(Jdbc.BiRowMapper.to(ShortBean.class))
                            .orElseThrow()
                            .getWrapped());

            return reads;
        }

        private void assertWrapperReads(final String expression, final Short expected) throws Exception {
            for (final Map.Entry<String, ShortRead> read : wrapperReads().entrySet()) {
                assertEquals(expected, read.getValue().read(expression), read.getKey() + " of " + expression);
            }
        }

        private void assertWrapperReadsThrow(final String expression, final Class<? extends RuntimeException> expected) {
            for (final Map.Entry<String, ShortRead> read : wrapperReads().entrySet()) {
                final Throwable thrown = assertThrows(Throwable.class, () -> read.getValue().read(expression), read.getKey() + " of " + expression);
                assertSame(expected, thrown.getClass(), read.getKey() + " of " + expression + " threw " + thrown);
            }
        }

        @Test
        void sqlNullIsReadAsNull() throws Exception {
            for (final String type : Arrays.asList("TINYINT", "SMALLINT", "INT", "BIGINT", "DECIMAL(5, 1)", "DOUBLE PRECISION", "REAL", "BOOLEAN",
                    "VARCHAR(8)")) {
                assertWrapperReads("CAST(NULL AS " + type + ")", null);
            }

            assertEquals(Arrays.asList((short) 5, null),
                    JdbcUtil.prepareQuery(ds, "SELECT CAST(5 AS SMALLINT) UNION ALL SELECT NULL ORDER BY 1 NULLS LAST").list(Short.class));
        }

        @Test
        void integralValuesInRangeAreReadAsTheyAre() throws Exception {
            assertWrapperReads("CAST(5 AS TINYINT)", (short) 5);
            assertWrapperReads("CAST(-128 AS TINYINT)", (short) -128);
            assertWrapperReads("CAST(-7 AS SMALLINT)", (short) -7);
            assertWrapperReads("CAST(32767 AS SMALLINT)", Short.MAX_VALUE);
            assertWrapperReads("CAST(-32768 AS SMALLINT)", Short.MIN_VALUE);
            assertWrapperReads("CAST(1234 AS INT)", (short) 1234);
            assertWrapperReads("CAST(32767 AS INT)", Short.MAX_VALUE);
            assertWrapperReads("CAST(-32768 AS BIGINT)", Short.MIN_VALUE);
            assertWrapperReads("CAST(0 AS BIGINT)", (short) 0);
        }

        @Test
        void fractionalValuesAreTruncatedTowardZero() throws Exception {
            assertWrapperReads("CAST(12.5 AS DECIMAL(5, 1))", (short) 12);
            assertWrapperReads("CAST(1.9 AS DECIMAL(5, 2))", (short) 1);
            assertWrapperReads("CAST(-12.5 AS DECIMAL(5, 1))", (short) -12);
            assertWrapperReads("CAST(1.5 AS DOUBLE PRECISION)", (short) 1);
            assertWrapperReads("CAST(-1.9 AS DOUBLE PRECISION)", (short) -1);
            assertWrapperReads("CAST(2.5 AS REAL)", (short) 2);
            assertWrapperReads("CAST(32767.9 AS DECIMAL(7, 1))", Short.MAX_VALUE);
        }

        @Test
        void outOfRangeNumberThrowsArithmeticException() {
            assertWrapperReadsThrow("CAST(70000 AS INT)", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(-70000 AS INT)", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(70000 AS BIGINT)", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(32768 AS INT)", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(-32769 AS INT)", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(70000.5 AS DECIMAL(7, 1))", ArithmeticException.class);
            assertWrapperReadsThrow("CAST(70000.5 AS DOUBLE PRECISION)", ArithmeticException.class);
        }

        @Test
        void nonNumericValueThrowsNumberFormatException() {
            assertWrapperReadsThrow("TRUE", NumberFormatException.class);
            assertWrapperReadsThrow("FALSE", NumberFormatException.class);
            assertWrapperReadsThrow("' 12 '", NumberFormatException.class);
            assertWrapperReadsThrow("'1.9'", NumberFormatException.class);
            assertWrapperReadsThrow("'abc'", NumberFormatException.class);
        }

        @Test
        void integerTextIsParsed() throws Exception {
            assertWrapperReads("'12'", (short) 12);
            assertWrapperReads("'-32768'", Short.MIN_VALUE);
            assertWrapperReadsThrow("'70000'", ArithmeticException.class);
            assertWrapperReads("''", (short) 0);
        }

        @Test
        void daoQueryMethodReturningShortConvertsTheSameWay() throws SQLException {
            final ShortSrcDao dao = JdbcUtil.createDao(ShortSrcDao.class, ds);

            assertNull(dao.nullValue());
            assertEquals((short) -7, dao.smallintValue());
            assertEquals((short) 12, dao.decimalValue());
            assertSame(ArithmeticException.class, assertThrows(Throwable.class, dao::outOfRangeValue).getClass());
            assertSame(NumberFormatException.class, assertThrows(Throwable.class, dao::booleanValue).getClass());
        }

        private Object driverGetShort(final String expression) throws SQLException {
            return readRow(selectPrimitive(expression), rs -> {
                try {
                    return rs.getShort(1);
                } catch (final SQLException e) {
                    return SQLException.class;
                }
            });
        }

        private static void assertSameAsDriver(final Object expected, final Callable<Short> primitiveRead, final String description) throws Exception {
            if (expected instanceof Short) {
                assertEquals(expected, primitiveRead.call(), description);
            } else {
                assertTrue(assertThrows(Throwable.class, primitiveRead::call, description) instanceof SQLException, description);
            }
        }

        @Test
        void primitiveShortTargetsStillReadThroughResultSetGetShort() throws Exception {
            final List<String> expressions = Arrays.asList("CAST(NULL AS SMALLINT)", "CAST(-7 AS SMALLINT)", "CAST(12.5 AS DECIMAL(5, 1))",
                    "CAST(1.9 AS DECIMAL(5, 2))", "CAST(-12.5 AS DECIMAL(5, 1))", "CAST(1.5 AS DOUBLE PRECISION)", "CAST(2.5 AS REAL)", "CAST(70000 AS INT)",
                    "CAST(70000 AS BIGINT)", "TRUE", "' 12 '", "'1.9'", "''");
            boolean differsFromWrapper = false;
            boolean driverFailure = false;

            for (final String expression : expressions) {
                final Object expected = driverGetShort(expression);
                final String sql = selectPrimitive(expression);

                assertSameAsDriver(expected, () -> JdbcUtil.prepareQuery(ds, sql).queryForShort().orElseThrow(), "queryForShort() of " + expression);
                assertSameAsDriver(expected, () -> JdbcUtil.prepareQuery(ds, sql).queryForSingleValue(short.class).orElseThrow(),
                        "queryForSingleValue(short.class) of " + expression);
                assertSameAsDriver(expected, () -> readRow(sql, rs -> Jdbc.ColumnGetter.forType(short.class).get(rs, 1)),
                        "ColumnGetter.forType(short.class) of " + expression);
                assertSameAsDriver(expected,
                        () -> JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS primitive")
                                .findFirst(ShortBean.class)
                                .orElseThrow()
                                .getPrimitive(),
                        "short bean property of " + expression);

                driverFailure |= !(expected instanceof Short);

                if ("CAST(12.5 AS DECIMAL(5, 1))".equals(expression)) {
                    differsFromWrapper = !Short.valueOf((short) 12).equals(expected);
                }
            }

            assertSame(Jdbc.ColumnGetter.GET_SHORT, Jdbc.ColumnGetter.forType(short.class));
            assertTrue(differsFromWrapper);
            assertTrue(driverFailure);
        }

        @Test
        void primitiveShortTargetsReadSqlNullAsZero() throws Exception {
            final String sql = selectPrimitive("CAST(NULL AS SMALLINT)");

            assertEquals((short) 0, JdbcUtil.prepareQuery(ds, sql).queryForShort().orElseThrow());
            assertEquals((short) 0,
                    JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, CAST(NULL AS SMALLINT) AS primitive").findFirst(ShortBean.class).orElseThrow().getPrimitive());
            assertFalse(JdbcUtil.prepareQuery(ds, sql + " WHERE 1 = 0").queryForShort().isPresent());
        }

        private static Short getterValueOf(final Object driverValue) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn(driverValue);

            final Short result = Jdbc.ColumnGetter.forType(Short.class).get(rs, 1);

            verify(rs, never()).getShort(anyInt());
            verify(rs, never()).getShort(anyString());
            verify(rs, never()).wasNull();

            return result;
        }

        @Test
        void driverValueOfGetObjectIsConverted() throws SQLException {
            final Short same = Short.valueOf((short) 12345);

            assertSame(same, getterValueOf(same));
            assertNull(getterValueOf(null));
            assertEquals((short) 3, getterValueOf(Byte.valueOf((byte) 3)));
            assertEquals((short) -9, getterValueOf(Long.valueOf(-9L)));
            assertEquals(Short.MAX_VALUE, getterValueOf(BigInteger.valueOf(32767)));
            assertEquals((short) 2, getterValueOf(Float.valueOf(2.9f)));
            assertEquals((short) -2, getterValueOf(Double.valueOf(-2.9d)));
            assertEquals((short) 12, getterValueOf(new BigDecimal("12.999")));
            assertEquals((short) 42, getterValueOf("42"));

            assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(BigInteger.valueOf(32768))).getClass());
            assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Long.MAX_VALUE)).getClass());
            assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Double.NaN)).getClass());
            assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Double.POSITIVE_INFINITY)).getClass());
            assertSame(NumberFormatException.class, assertThrows(Throwable.class, () -> getterValueOf(Boolean.TRUE)).getClass());
            assertSame(NumberFormatException.class, assertThrows(Throwable.class, () -> getterValueOf(" 12 ")).getClass());
        }

        @Test
        void driverFailureOfGetObjectPropagates() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLException failure = new SQLException("getObject failed");
            when(rs.getObject(1)).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.ColumnGetter.forType(Short.class).get(rs, 1)));
        }
    }

    // Bracket alias SQL integration tests

    @Nested
    @Tag("integration")
    class BracketAliasIntegrationTests {
        @Test
        void insertConversionPreservesBracketAliasesAndSeparatesFollowingValues() throws Exception {
            Connection conn = mock(Connection.class);
            DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(conn.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn("Microsoft SQL Server");
            when(metadata.getDatabaseProductVersion()).thenReturn("16.0");
            DataSource ds = dataSource(conn);
            for (String alias : new String[] { "[x']", "[x\"]", "[x/*]", "[x--]", "[x$$]", "[x]]']" }) {
                String expression = "(SELECT name " + alias + " FROM t WHERE name = 'a]')";
                assertEquals("UPDATE dest SET a = " + expression + ", b = 2 WHERE id = 1",
                        JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO dest(a, b) VALUES (" + expression + ", 2)", "id = 1"));
            }
        }

        @Test
        void insertConversionKeepsBracketCharactersInsideStringLiteralsOfArraySubscripts() throws Exception {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:bracket_in_array_literal");
            String expression = "(ARRAY[10, 20])[CASE WHEN 'a]' = 'a]' THEN 1 ELSE 2 END]";
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT " + expression)) {
                assertTrue(rows.next());
                assertEquals(10, rows.getInt(1));
                assertEquals("UPDATE dest SET a = " + expression + ", b = 2",
                        JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO dest(a, b) VALUES (" + expression + ", 2)"));
            }
        }

        private static DataSource dataSource(Connection conn) throws SQLException {
            DataSource ds = mock(DataSource.class);
            when(ds.getConnection()).thenReturn(conn);
            return ds;
        }
    }

    @Test
    void columnOneGetByTypeReturnsStandardAndCachedReaders() throws SQLException {
        final RowMapper<String> standard = ColumnOne.get(Type.of(String.class));
        assertSame(ColumnOne.GET_STRING, standard);
        when(mockResultSet.getString(1)).thenReturn("hello");
        assertEquals("hello", standard.apply(mockResultSet));

        final Type<java.util.UUID> uuidType = Type.of(java.util.UUID.class);
        final RowMapper<java.util.UUID> cached = ColumnOne.get(uuidType);
        final java.util.UUID expected = java.util.UUID.randomUUID();
        when(mockResultSet.getString(1)).thenReturn(expected.toString());
        when(mockResultSet.getObject(1)).thenReturn(expected.toString());
        assertEquals(expected, cached.apply(mockResultSet));
    }

    @Test
    void ownsTypeHandlesRecognizesNClobAndAllJdbcHandleTypes() {
        assertTrue(Jdbc.ownsTypeHandles(Type.of(java.sql.Blob.class)));
        assertTrue(Jdbc.ownsTypeHandles(Type.of(java.sql.Clob.class)));
        assertTrue(Jdbc.ownsTypeHandles(Type.of(java.sql.NClob.class)));
        assertTrue(Jdbc.ownsTypeHandles(Type.of(java.sql.Array.class)));
        assertTrue(Jdbc.ownsTypeHandles(Type.of(java.sql.SQLXML.class)));
        assertTrue(Jdbc.ownsTypeHandles(Type.of(Object.class)));
        assertFalse(Jdbc.ownsTypeHandles(Type.of(String.class)));
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void holderElementTypeStopsOnSelfReferentialHolderType() {
        final Type selfType = mock(Type.class);
        when(selfType.javaType()).thenReturn(java.util.Optional.class);
        when(selfType.elementType()).thenReturn(selfType);

        assertSame(selfType, Jdbc.holderElementType(selfType));
    }

    private static final class PrefixedString extends AbstractType<String> {
        private final String prefix;

        PrefixedString(final String prefix) {
            super("String");
            this.prefix = prefix;
        }

        @Override
        public Class<String> javaType() {
            return String.class;
        }

        @Override
        public String stringOf(final String value) {
            return value;
        }

        @Override
        public String valueOf(final String value) {
            return prefix + value;
        }

        @Override
        public String get(final ResultSet rs, final int columnIndex) throws SQLException {
            return valueOf(rs.getString(columnIndex));
        }
    }

    private static final class CountingLabels extends LinkedList<String> {
        private static final long serialVersionUID = 1L;
        private int indexedReads;

        @Override
        public String get(final int index) {
            indexedReads++;
            return super.get(index);
        }
    }
}
