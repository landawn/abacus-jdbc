package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.jdbc.Jdbc.BiParametersSetter;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;

import lombok.Data;

class JdbcTest extends JdbcTestSupport {

    private static final AtomicBoolean NULL_TCCL_PROBE_INITIALIZED = new AtomicBoolean();

    public static final class NullTcclNonDriverProbe {
        static {
            NULL_TCCL_PROBE_INITIALIZED.set(true);
        }
    }

    /** A {@code BiRowMapper.apply} or {@code BiRowConsumer.accept} call. */
    @FunctionalInterface
    interface RowCall {
        void call(ResultSet rs, List<String> columnLabels) throws SQLException;
    }

    public static class RowHolder {
        private Row row;

        public Row getRow() {
            return row;
        }

        public void setRow(final Row row) {
            this.row = row;
        }
    }

    public static class Row {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // Core Jdbc & JdbcFailures tests

    @Test
    public void testNullHandling() throws SQLException {
        // Test null ResultSet in ResultExtractor
        Dataset dataset = Jdbc.ResultExtractor.TO_DATASET.apply(null);
        assertNotNull(dataset);
        assertTrue(dataset.isEmpty());

        // Test null ResultSet in BiResultExtractor
        Dataset biDataset = Jdbc.BiResultExtractor.TO_DATASET.apply(null, Arrays.asList("col1"));
        assertNotNull(biDataset);
        assertTrue(biDataset.isEmpty());
    }

    @Test
    public void testNullArguments() {
        assertThrows(IllegalArgumentException.class, () -> {
            Jdbc.BiParametersSetter.forArray(null, TestEntity.class);
        });

        assertThrows(IllegalArgumentException.class, () -> {
            Jdbc.BiParametersSetter.forArray(Arrays.asList("field"), null);
        });

        assertThrows(IllegalArgumentException.class, () -> {
            Jdbc.ResultExtractor.toMap(null, rs -> rs.getString("value"));
        });

        assertThrows(IllegalArgumentException.class, () -> {
            Jdbc.RowMapper.builder(null);
        });
    }

    @Test
    public void testTypeConversions() throws SQLException {
        // Test various type conversions through ColumnGetter
        when(mockResultSet.getBigDecimal(1)).thenReturn(new BigDecimal("123.45"));

        Jdbc.ColumnGetter<BigDecimal> bigDecimalGetter = Jdbc.ColumnGetter.forType(BigDecimal.class);
        BigDecimal bd = bigDecimalGetter.get(mockResultSet, 1);
        assertNotNull(bd);
        // Verify the BigDecimal value is preserved exactly
        assertEquals(new BigDecimal("123.45"), bd);
        assertEquals(0, bd.compareTo(new BigDecimal("123.45")));

        // Verify ColumnGetter.get returns a working getter for String type
        when(mockResultSet.getString(1)).thenReturn("hello");
        Jdbc.ColumnGetter<String> stringGetter = Jdbc.ColumnGetter.forType(String.class);
        assertEquals("hello", stringGetter.get(mockResultSet, 1));
    }

    @Test
    public void testEmptyResultSet() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        // Test with various extractors
        Jdbc.ResultExtractor<List<String>> listExtractor = Jdbc.ResultExtractor.toList(rs -> rs.getString("name"));
        List<String> emptyList = listExtractor.apply(mockResultSet);
        assertTrue(emptyList.isEmpty());

        Jdbc.ResultExtractor<Map<Integer, String>> mapExtractor = Jdbc.ResultExtractor.toMap(rs -> rs.getInt("id"), rs -> rs.getString("name"));
        Map<Integer, String> emptyMap = mapExtractor.apply(mockResultSet);
        assertTrue(emptyMap.isEmpty());
    }

    @Test
    public void testComplexScenarios() throws SQLException {
        // Test ResultExtractor with merge function handling duplicates
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString("key")).thenReturn("A", "A", "B");
        when(mockResultSet.getInt("value")).thenReturn(10, 20, 30);

        Jdbc.ResultExtractor<Map<String, Integer>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getString("key"), rs -> rs.getInt("value"), Integer::sum,
                TreeMap::new);

        Map<String, Integer> result = extractor.apply(mockResultSet);
        assertTrue(result instanceof TreeMap);
        assertEquals(2, result.size());
        assertEquals(30, result.get("A")); // 10 + 20
        assertEquals(30, result.get("B"));
    }

    @Test
    void featureDetectionDoesNotTreatArbitraryDriverFailuresAsUnsupportedOperations() {
        assertFalse(JdbcFailures.isFeatureNotSupported(new IllegalStateException("unsupported")));
        assertFalse(JdbcFailures.isFeatureNotSupported(new SQLException("syntax error", "42000")));
        assertTrue(JdbcFailures.isFeatureNotSupported(new SQLException("optional feature", "0A001")));
    }

    @Test
    void restoreInterruptIfInterruptedHandlesWrapperChainsDepthLimitCyclesAndNonInterrupts() {
        try {
            Thread.interrupted();

            // Direct InterruptedException and UncheckedInterruptedException
            JdbcFailures.restoreInterruptIfInterrupted(new InterruptedException("direct"));
            assertTrue(Thread.interrupted());

            JdbcFailures.restoreInterruptIfInterrupted(new UncheckedInterruptedException(new InterruptedException("unchecked")));
            assertTrue(Thread.interrupted());

            // Single InvocationTargetException and UndeclaredThrowableException
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(new InterruptedException("ite")));
            assertTrue(Thread.interrupted());

            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(new InterruptedException("ute")));
            assertTrue(Thread.interrupted());

            // Nested alternating InvocationTargetException / UndeclaredThrowableException chains
            final Throwable nestedChecked = new UndeclaredThrowableException(
                    new InvocationTargetException(new UndeclaredThrowableException(new InterruptedException("nested"))));
            JdbcFailures.restoreInterruptIfInterrupted(nestedChecked);
            assertTrue(Thread.interrupted());

            final Throwable nestedUnchecked = new InvocationTargetException(
                    new UndeclaredThrowableException(new UncheckedInterruptedException(new InterruptedException("nested-unchecked"))));
            JdbcFailures.restoreInterruptIfInterrupted(nestedUnchecked);
            assertTrue(Thread.interrupted());

            // Depth limit: 15 wrappers deep still finds the interruption at depth 15; 16 wrappers stops at the depth cap.
            Throwable depth15 = new InterruptedException("depth-15");
            for (int i = 0; i < 15; i++) {
                depth15 = new InvocationTargetException(depth15);
            }
            JdbcFailures.restoreInterruptIfInterrupted(depth15);
            assertTrue(Thread.interrupted());

            Throwable depth16 = new InterruptedException("depth-16");
            for (int i = 0; i < 16; i++) {
                depth16 = new InvocationTargetException(depth16);
            }
            JdbcFailures.restoreInterruptIfInterrupted(depth16);
            assertFalse(Thread.interrupted());

            // Cyclic InvocationTargetException target must terminate cleanly without hanging.
            final InvocationTargetException cyclic = new InvocationTargetException(null) {
                private static final long serialVersionUID = 1L;

                @Override
                public Throwable getTargetException() {
                    return this;
                }
            };
            JdbcFailures.restoreInterruptIfInterrupted(cyclic);
            assertFalse(Thread.interrupted());

            // Null failure and null targets leave interrupt flag false.
            JdbcFailures.restoreInterruptIfInterrupted(null);
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(null));
            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(null));
            assertFalse(Thread.interrupted());

            // Non-interrupted wrappers leave interrupt flag false.
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(new SQLException("sql")));
            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(new IllegalStateException("other")));
            JdbcFailures.restoreInterruptIfInterrupted(new RuntimeException(new InterruptedException("not-unwrapped")));
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void loadDriverClassWithoutInitHandlesNullContextClassLoaderAndBootstrapFallback() {
        final String probeName = JdbcTest.class.getName() + "$NullTcclNonDriverProbe";
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get());

        // Exercise private 1-arg loadDriverClassWithoutInit via createConnection when TCCL is null.
        final Thread current = Thread.currentThread();
        final ClassLoader originalTccl = current.getContextClassLoader();
        try {
            current.setContextClassLoader(null);
            final ClassCastException cce = assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection(probeName, "jdbc:h2:mem:ignored", "sa", ""));
            assertTrue(cce.getMessage().contains("NullTcclNonDriverProbe"), cce.getMessage());
            assertFalse(NULL_TCCL_PROBE_INITIALIZED.get(), "non-Driver probe must not be initialized when TCCL is null");

            final IllegalArgumentException missingViaTccl = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.createConnection("com.example.nonexistent.MissingDriver", "jdbc:h2:mem:ignored", "sa", ""));
            assertInstanceOf(ClassNotFoundException.class, missingViaTccl.getCause());
        } finally {
            current.setContextClassLoader(originalTccl);
        }

        // Exercise package-private 3-arg helper directly: (null, non-null fallback).
        final Class<?> loadedViaFallback = JdbcUtil.loadDriverClassWithoutInit(probeName, null, JdbcUtil.class.getClassLoader());
        assertEquals(probeName, loadedViaFallback.getName());
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get(), "loadDriverClassWithoutInit must not run <clinit>");

        // Exercise (null, null) bootstrap class loader path.
        assertSame(String.class, JdbcUtil.loadDriverClassWithoutInit("java.lang.String", null, null));
        final IllegalArgumentException missingBootstrap = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.loadDriverClassWithoutInit("com.example.nonexistent.BootstrapMissingDriver", null, null));
        assertInstanceOf(ClassNotFoundException.class, missingBootstrap.getCause());

        // Exercise non-null contextLoader miss falling back to fallbackLoader.
        final ClassLoader bootstrapOnlyLoader = new ClassLoader(null) {
        };
        assertSame(loadedViaFallback, JdbcUtil.loadDriverClassWithoutInit(probeName, bootstrapOnlyLoader, JdbcUtil.class.getClassLoader()));
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get());

        final IllegalArgumentException missingBoth = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.loadDriverClassWithoutInit("com.example.nonexistent.MissingInBoth", bootstrapOnlyLoader, JdbcUtil.class.getClassLoader()));
        assertInstanceOf(ClassNotFoundException.class, missingBoth.getCause());
    }

    // Null ResultSet / null label list / ColumnOne setter validation tests

    @Test
    void rowMapperBuilderMappersRejectNullResultSet() {
        final List<RowMapper<?>> mappers = List.of(RowMapper.builder().toArray(), RowMapper.builder().toList(),
                RowMapper.builder().toCollection(ArrayList::new), RowMapper.builder().toMap(), RowMapper.builder().to(row -> row.length()),
                RowMapper.builder().to((labels, row) -> row.length()));

        for (final RowMapper<?> mapper : mappers) {
            assertThrows(IllegalArgumentException.class, () -> mapper.apply(null));
        }
    }

    @Test
    void columnOneSetRejectsNullQuery() {
        assertThrows(IllegalArgumentException.class, () -> ColumnOne.set(String.class).accept(null, "Bob"));
        assertThrows(IllegalArgumentException.class, () -> ColumnOne.set(Type.of(String.class)).accept(null, "Bob"));
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void columnOneSetConstantsRejectNullQuery() throws Exception {
        final List<String> names = new ArrayList<>();

        for (final Field field : ColumnOne.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !BiParametersSetter.class.isAssignableFrom(field.getType())) {
                continue;
            }

            names.add(field.getName());
            final BiParametersSetter<AbstractQuery, Object> setter = (BiParametersSetter) field.get(null);

            final IllegalArgumentException nullQuery = assertThrows(IllegalArgumentException.class, () -> setter.accept(null, null), field.getName());
            assertEquals("'preparedQuery' cannot be null", nullQuery.getMessage(), field.getName());
        }

        assertTrue(names.stream().allMatch(name -> name.startsWith("SET_")), names.toString());
        assertEquals(21, names.size(), names.toString());
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void columnOneSetConstantsStillBindTheFirstParameter() throws SQLException {
        final AbstractQuery query = mock(AbstractQuery.class);

        ((BiParametersSetter) ColumnOne.SET_STRING).accept(query, "Bob");
        ((BiParametersSetter) ColumnOne.SET_LONG).accept(query, 7L);
        ((BiParametersSetter) ColumnOne.SET_OBJECT).accept(query, "x");

        verify(query).setString(1, "Bob");
        verify(query).setLong(1, Long.valueOf(7L));
        verify(query).setObject(1, "x");
    }

    private static Arguments mapper(final String name, final BiRowMapper<?> mapper) {
        return Arguments.of(name, (RowCall) mapper::apply);
    }

    private static Arguments consumer(final String name, final BiRowConsumer consumer) {
        return Arguments.of(name, (RowCall) consumer::accept);
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> biRowMappersAndConsumers() {
        final Map<String, String> prefixMap = Map.of("r", "row");

        return Stream.of(mapper("TO_ARRAY", BiRowMapper.TO_ARRAY), mapper("TO_LIST", BiRowMapper.TO_LIST), mapper("TO_MAP", BiRowMapper.TO_MAP),
                mapper("TO_LINKED_HASH_MAP", BiRowMapper.TO_LINKED_HASH_MAP), mapper("TO_ENTITY_ID", BiRowMapper.TO_ENTITY_ID),

                mapper("to(Object[])", BiRowMapper.to(Object[].class)), mapper("to(String[])", BiRowMapper.to(String[].class)),
                mapper("to(List)", BiRowMapper.to(List.class)), mapper("to(ArrayList)", BiRowMapper.to(ArrayList.class)),
                mapper("to(Map)", BiRowMapper.to(Map.class)), mapper("to(LinkedHashMap)", BiRowMapper.to(LinkedHashMap.class)),
                mapper("to(bean)", BiRowMapper.to(Row.class)), mapper("to(scalar)", BiRowMapper.to(String.class)),

                mapper("to(Object[], true)", BiRowMapper.to(Object[].class, true)), mapper("to(List, true)", BiRowMapper.to(List.class, true)),
                mapper("to(Map, true)", BiRowMapper.to(Map.class, true)), mapper("to(bean, true)", BiRowMapper.to(Row.class, true)),
                mapper("to(scalar, true)", BiRowMapper.to(String.class, true)),

                mapper("to(Object[], filter, converter)", BiRowMapper.to(Object[].class, s -> true, s -> s)),
                mapper("to(List, filter, converter)", BiRowMapper.to(List.class, s -> true, s -> s)),
                mapper("to(Map, filter, converter)", BiRowMapper.to(Map.class, s -> true, s -> s)),
                mapper("to(bean, filter, converter)", BiRowMapper.to(Row.class, s -> true, s -> s)),
                mapper("to(scalar, null, null)", BiRowMapper.to(String.class, null, null)),

                mapper("to(Object[], filter, converter, true)", BiRowMapper.to(Object[].class, s -> true, s -> s, true)),
                mapper("to(List, filter, converter, true)", BiRowMapper.to(List.class, s -> true, s -> s, true)),
                mapper("to(Map, filter, converter, true)", BiRowMapper.to(Map.class, s -> true, s -> s, true)),
                mapper("to(bean, filter, converter, true)", BiRowMapper.to(Row.class, s -> true, s -> s, true)),
                mapper("to(bean, filter, null, false)", BiRowMapper.to(Row.class, s -> true, null, false)),
                mapper("to(bean, null, converter, false)", BiRowMapper.to(Row.class, null, s -> s, false)),
                mapper("to(scalar, null, null, true)", BiRowMapper.to(String.class, null, null, true)),

                mapper("to(bean, prefixMap)", BiRowMapper.to(RowHolder.class, prefixMap)),
                mapper("to(bean, prefixMap, true)", BiRowMapper.to(RowHolder.class, prefixMap, true)),
                mapper("to(bean, emptyPrefixMap)", BiRowMapper.to(RowHolder.class, Map.of())),
                mapper("to(bean, nullPrefixMap, true)", BiRowMapper.to(RowHolder.class, (Map<String, String>) null, true)),

                mapper("toMap(entryFilter, mapSupplier)", BiRowMapper.toMap((key, value) -> true, size -> new HashMap<String, Object>())),
                mapper("toMap(rowExtractor, entryFilter, mapSupplier)", BiRowMapper.toMap((rs, row) -> {
                }, (key, value) -> true, size -> new HashMap<String, Object>())), mapper("toMap(converter)", BiRowMapper.toMap(label -> label)),
                mapper("toMap(converter, mapSupplier)", BiRowMapper.toMap(label -> label, size -> new HashMap<String, Object>())),
                mapper("toMap(rowExtractor)", BiRowMapper.toMap((rs, row) -> {
                })), mapper("toMap(rowExtractor, converter, mapSupplier)", BiRowMapper.toMap((rs, row) -> {
                }, label -> label, size -> new HashMap<String, Object>())),

                mapper("toArray(columnGetter)", BiRowMapper.toArray(ColumnGetter.GET_OBJECT)),
                mapper("toList(columnGetter)", BiRowMapper.toList(ColumnGetter.GET_OBJECT)),
                mapper("toCollection(columnGetter, supplier)", BiRowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> new ArrayList<Object>(size))),
                mapper("toDisposableObjArray()", BiRowMapper.toDisposableObjArray()),
                mapper("toDisposableObjArray(Class)", BiRowMapper.toDisposableObjArray(Row.class)),

                mapper("builder().to(Object[])", BiRowMapper.builder().to(Object[].class)), mapper("builder().to(List)", BiRowMapper.builder().to(List.class)),
                mapper("builder().to(Map)", BiRowMapper.builder().to(Map.class)), mapper("builder().to(bean)", BiRowMapper.builder().to(Row.class)),
                mapper("builder().to(scalar)", BiRowMapper.builder().to(String.class)),
                mapper("builder().to(Object[], true)", BiRowMapper.builder().to(Object[].class, true)),
                mapper("builder().to(List, true)", BiRowMapper.builder().to(List.class, true)),
                mapper("builder().to(Map, true)", BiRowMapper.builder().to(Map.class, true)),
                mapper("builder().to(bean, true)", BiRowMapper.builder().to(Row.class, true)),
                mapper("builder().to(scalar, true)", BiRowMapper.builder().to(String.class, true)),
                mapper("builder(columnGetter).getString(name).to(bean)", BiRowMapper.builder(ColumnGetter.GET_STRING).getString("name").to(Row.class)),

                mapper("combine(TO_ARRAY, TO_LIST)", BiRowMapper.combine(BiRowMapper.TO_ARRAY, BiRowMapper.TO_LIST)),
                mapper("combine(TO_ARRAY, TO_LIST, TO_MAP)", BiRowMapper.combine(BiRowMapper.TO_ARRAY, BiRowMapper.TO_LIST, BiRowMapper.TO_MAP)),
                mapper("TO_ARRAY.andThen(...)", BiRowMapper.TO_ARRAY.andThen(row -> row.length)),

                consumer("forEachColumn", BiRowConsumer.forEachColumn((rs, columnIndex) -> {
                })), consumer("forDisposableObjArray(consumer)", BiRowConsumer.forDisposableObjArray((labels, row) -> {
                })), consumer("forDisposableObjArray(Class, consumer)", BiRowConsumer.forDisposableObjArray(Row.class, (labels, row) -> {
                })), consumer("forEachColumn(...).andThen(...)", BiRowConsumer.forEachColumn((rs, columnIndex) -> {
                }).andThen((rs, labels) -> {
                })));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("biRowMappersAndConsumers")
    void biRowMappersAndConsumersRejectNullResultSetAndNullLabelList(final String name, final RowCall call) {
        final IllegalArgumentException nullResultSet = assertThrows(IllegalArgumentException.class, () -> call.call(null, List.of("a")), name);
        assertEquals("'rs' cannot be null", nullResultSet.getMessage(), name);

        final IllegalArgumentException nullLabels = assertThrows(IllegalArgumentException.class, () -> call.call(mock(ResultSet.class), null), name);
        assertTrue(Arrays.asList("'columnLabels' cannot be null", "'columnLabelList' cannot be null").contains(nullLabels.getMessage()),
                name + ": " + nullLabels.getMessage());
    }

    @Test
    void documentedColumnFiltersAcceptColumnWithoutLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(3);
        when(rs.getObject(1)).thenReturn("Bob");
        when(rs.getString(1)).thenReturn("Bob");
        when(rs.getObject(2)).thenReturn("x");
        when(rs.getObject(3)).thenReturn("y");
        final List<String> labels = Arrays.asList("NAME", null, "temp_value");

        final BiRowMapper<Row> mapper = BiRowMapper.to(Row.class, colName -> colName != null && !colName.startsWith("temp_"),
                colName -> colName.toLowerCase(Locale.ROOT));
        assertEquals("Bob", mapper.apply(rs, labels).getName());

        final BiRowMapper<Map<String, Object>> mapMapper = BiRowMapper.toMap((key, value) -> key != null && !key.startsWith("_") && value != null,
                size -> new TreeMap<>());
        assertEquals(Map.of("NAME", "Bob", "temp_value", "y"), mapMapper.apply(rs, labels));
    }

    // Key comparison integration tests

    @Data
    @Table("clock_entry")
    public static class ClockEntry {
        @Id
        private OffsetTime alarm;
        private String label;
    }

    public interface ClockDao extends CrudDao<ClockEntry, OffsetTime, ClockDao> {
    }

    @Data
    @Table("calendar_entry")
    public static class CalendarEntry {
        @Id
        private Calendar stamp;
        private String label;
    }

    public interface CalendarEntryDao extends CrudDao<CalendarEntry, Calendar, CalendarEntryDao> {
    }

    @Data
    @Table("calendar_entry")
    public static class GregorianEntry {
        @Id
        private GregorianCalendar stamp;
        private String label;
    }

    public interface GregorianEntryDao extends CrudDao<GregorianEntry, GregorianCalendar, GregorianEntryDao> {
    }

    @Data
    @Table("time_entry")
    public static class TimeEntry {
        @Id
        private OffsetDateTime stamp;
        private ZonedDateTime zoned;
        private Date workDay;
        private Time tick;
        private Double gain;
        private Float weight;
        private String label;
    }

    @Data
    @Table("time_owner")
    public static class TimeOwner {
        @Id
        private Long id;
        private OffsetDateTime stamp;
        private ZonedDateTime zoned;
        private Date workDay;
        private Time tick;
        private Double gain;
        private Float weight;
        private OffsetTime alarm;
        @JoinedBy("alarm")
        private List<ClockEntry> byClock;
        @JoinedBy("stamp")
        private List<TimeEntry> byStamp;
        @JoinedBy({ "zoned", "workDay", "tick", "gain", "weight" })
        private List<TimeEntry> byComponents;
    }

    public interface TimeEntryDao extends CrudDao<TimeEntry, OffsetDateTime, TimeEntryDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface TimeOwnerDao extends CrudDao<TimeOwner, Long, TimeOwnerDao>, CrudJoinEntityHelper<TimeOwner, Long, TimeOwnerDao> {
    }

    @Nested
    @Tag("integration")
    class KeyComparisonIntegrationTests {
        private final JdbcDataSource ds = new JdbcDataSource();
        private Connection connection;
        private TimeEntryDao dao;
        private TimeEntry stored;
        private TimeEntry alias;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds.setURL("jdbc:h2:mem:jdbc_key_comparison_" + System.nanoTime());
            connection = ds.getConnection();
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("CREATE TABLE time_entry(stamp TIMESTAMP(9) PRIMARY KEY, zoned TIMESTAMP(9), work_day DATE, tick TIME, "
                        + "gain DOUBLE, weight REAL, label VARCHAR(20))");
                stmt.execute("INSERT INTO time_entry VALUES(TIMESTAMP '2025-01-10 12:00:00.123456789', TIMESTAMP '2025-01-10 13:00:00.987654321', "
                        + "DATE '2025-01-10', TIME '12:00:00', 0.0, 0.0, 'stored')");
            }

            dao = JdbcUtil.createDao(TimeEntryDao.class, ds);
            stored = dao.list(Filters.isNotNull("stamp")).getFirst();
            // Derive both spellings from the driver's local representation so the test also works in UTC.
            final ZoneOffset offset = stored.getStamp().getOffset().equals(ZoneOffset.UTC) ? ZoneOffset.ofHours(7) : ZoneOffset.UTC;
            alias = new TimeEntry();
            alias.setStamp(stored.getStamp().withOffsetSameInstant(offset));
            alias.setZoned(stored.getZoned().withZoneSameInstant(offset));
            alias.setWorkDay(new Date(stored.getWorkDay().getTime() + 123_456L));
            alias.setTick(new Time(stored.getTick().getTime() + 86_400_000L));
            alias.setGain(-0.0d);
            alias.setWeight(-0.0f);
            alias.setLabel("stale");
            assertNotEquals(stored.getStamp(), alias.getStamp());
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            if (connection != null) {
                connection.close();
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void refreshesBothSpellingsWhilePreservingTheOriginalId(final int batchSize) throws SQLException {
            final OffsetDateTime original = alias.getStamp();
            final TimeEntry missing = new TimeEntry();
            missing.setStamp(original.plusNanos(1));
            missing.setLabel("unmatched");
            stored.setLabel("stale");
            assertEquals(2, dao.batchRefresh(List.of(alias, stored, missing), List.of("label"), batchSize));
            assertSame(original, alias.getStamp());
            assertEquals("stored", stored.getLabel());
            assertEquals("stored", alias.getLabel());
            assertEquals("unmatched", missing.getLabel());
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void upsertFindsOneRowAcrossOffsets(final int batchSize) throws SQLException {
            final List<TimeEntry> result = dao.batchUpsert(List.of(stored, alias), List.of("stamp"), batchSize);
            assertSame(result.getFirst(), result.getLast());
            assertEquals("stale", dao.getOrNull(stored.getStamp()).getLabel());
            assertEquals(1, dao.list(Filters.isNotNull("stamp")).size());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchOperationsUseTheActualPrecisionOfTheBoundKey(final boolean microseconds) throws SQLException {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("UPDATE time_entry SET stamp = TIMESTAMP '2025-01-10 12:00:00.123456000'");
            }
            final DataSource source = microseconds ? withMicrosecondBindings(DataSource.class, ds) : ds;
            final TimeEntryDao entries = JdbcUtil.createDao(TimeEntryDao.class, source);
            final TimeEntry exact = entries.list(Filters.isNotNull("stamp")).getFirst();
            final TimeEntry other = new TimeEntry();
            final OffsetDateTime original = exact.getStamp().plusNanos(1);
            other.setStamp(original);
            other.setLabel("untouched");
            final List<TimeEntry> batch = List.of(exact, other);

            // The scalar query is the reference for both cases. Do not round the application's ID in place.
            assertEquals(microseconds, entries.getOrNull(original) != null);
            assertEquals(microseconds ? 2 : 1, entries.batchRefresh(batch, List.of("label")));
            assertEquals(microseconds ? "stored" : "untouched", other.getLabel());
            assertSame(original, other.getStamp());

            final TimeOwner first = owner(exact);
            final TimeOwner second = owner(other);
            JdbcUtil.createDao(TimeOwnerDao.class, source).loadJoinEntities(List.of(first, second), "byStamp");
            assertEquals(List.of(exact), first.getByStamp());
            assertEquals(microseconds ? List.of(exact) : List.of(), second.getByStamp());

            other.setLabel("last");
            final List<TimeEntry> saved = entries.batchUpsert(batch, List.of("stamp"));
            if (microseconds) {
                assertSame(saved.getFirst(), saved.getLast());
            } else {
                assertNotSame(saved.getFirst(), saved.getLast());
            }
            assertEquals(microseconds ? "last" : "stored", entries.getOrNull(exact.getStamp()).getLabel());
            assertEquals("last", entries.getOrNull(original).getLabel());
            assertEquals(microseconds ? 1 : 2, entries.count(Filters.isNotNull("stamp")));
        }

        private static <T> T withMicrosecondBindings(final Class<T> type, final T delegate) {
            return type.cast(Proxy.newProxyInstance(JdbcTest.class.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
                if ("equals".equals(method.getName())) {
                    return proxy == args[0];
                }
                if ("setTimestamp".equals(method.getName()) && args[1] instanceof final Timestamp stamp) {
                    args[1] = Timestamp.from(stamp.toInstant().truncatedTo(ChronoUnit.MICROS));
                }
                try {
                    final Object result = method.invoke(delegate, args);
                    return switch (method.getName()) {
                        case "getConnection" -> withMicrosecondBindings(Connection.class, (Connection) result);
                        case "prepareStatement" -> withMicrosecondBindings(PreparedStatement.class, (PreparedStatement) result);
                        default -> result;
                    };
                } catch (final InvocationTargetException e) {
                    throw e.getCause();
                }
            }));
        }

        @Test
        void upsertMatchesSqlDateAndTimeSignedZerosAndZonesTogether() throws SQLException {
            final List<TimeEntry> result = dao.batchUpsert(List.of(stored, alias), List.of("zoned", "workDay", "tick", "gain", "weight"));
            assertSame(result.getFirst(), result.getLast());
            assertEquals(stored.getStamp(), result.getLast().getStamp());
            assertEquals("stale", dao.getOrNull(stored.getStamp()).getLabel());
        }

        @ParameterizedTest
        @ValueSource(strings = { "byStamp", "byComponents" })
        void batchJoinsResolveAmbiguousNativeKeys(final String property) throws SQLException {
            final TimeOwnerDao owners = JdbcUtil.createDao(TimeOwnerDao.class, ds);
            final TimeOwner first = owner(stored);
            final TimeOwner second = owner(alias);
            owners.loadJoinEntities(List.of(first, second), property);
            for (final TimeOwner item : List.of(first, second)) {
                assertEquals(List.of(stored), property.equals("byStamp") ? item.getByStamp() : item.getByComponents());
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void timeWithTimeZoneMatchesEquivalentOffsetsAndKeepsNanoseconds(final int batchSize) throws SQLException {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("CREATE TABLE clock_entry(alarm TIME(9) WITH TIME ZONE PRIMARY KEY, label VARCHAR(20))");
                stmt.execute("INSERT INTO clock_entry VALUES(TIME WITH TIME ZONE '08:30:00.123456789+00', 'stored')");
            }

            final ClockDao clocks = JdbcUtil.createDao(ClockDao.class, ds);
            final ClockEntry exact = clocks.list(Filters.isNotNull("alarm")).getFirst();
            final OffsetTime differentOffset = exact.getAlarm().withOffsetSameInstant(ZoneOffset.ofHours(1));
            final ClockEntry equivalent = new ClockEntry();
            equivalent.setAlarm(differentOffset);
            final ClockEntry missing = new ClockEntry();
            missing.setAlarm(differentOffset.plusNanos(1));
            missing.setLabel("untouched");

            assertEquals("stored", clocks.getOrNull(differentOffset).getLabel());
            assertEquals(2, clocks.batchRefresh(List.of(equivalent, exact, missing), List.of("label"), batchSize));
            assertSame(differentOffset, equivalent.getAlarm());
            assertEquals("stored", equivalent.getLabel());
            assertEquals("untouched", missing.getLabel());

            final TimeOwner first = new TimeOwner();
            first.setAlarm(exact.getAlarm());
            final TimeOwner second = new TimeOwner();
            second.setAlarm(differentOffset);
            JdbcUtil.createDao(TimeOwnerDao.class, ds).loadJoinEntities(List.of(first, second), "byClock");
            assertEquals(List.of(exact), first.getByClock());
            assertEquals(List.of(exact), second.getByClock());

            equivalent.setLabel("updated");
            final List<ClockEntry> result = clocks.batchUpsert(List.of(exact, equivalent), List.of("alarm"), batchSize);
            assertSame(result.getFirst(), result.getLast());
            assertEquals("updated", clocks.getOrNull(exact.getAlarm()).getLabel());
        }

        @Test
        void acceptsCalendarSubtypesAndVerifiesTheirInstant() throws SQLException {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("CREATE TABLE calendar_entry(stamp TIMESTAMP PRIMARY KEY, label VARCHAR(20))");
                stmt.execute("INSERT INTO calendar_entry VALUES(TIMESTAMP '2025-01-10 12:01:02.345', 'stored')");
            }
            final CalendarEntryDao entries = JdbcUtil.createDao(CalendarEntryDao.class, ds);
            final CalendarEntry first = entries.list(Filters.isNotNull("stamp")).getFirst();
            final Calendar secondKey = (Calendar) first.getStamp().clone();
            secondKey.setTimeZone(TimeZone.getTimeZone(first.getStamp().getTimeZone().getRawOffset() == 0 ? "GMT+07:00" : "GMT"));
            assertNotEquals(first.getStamp(), secondKey);
            final CalendarEntry second = new CalendarEntry();
            second.setStamp(secondKey);

            assertEquals(1, entries.batchGet(List.of(secondKey, first.getStamp())).size());
            assertEquals(2, entries.batchRefresh(List.of(first, second), List.of("label")));
            assertEquals("stored", second.getLabel());
            assertSame(secondKey, second.getStamp());
        }

        @Test
        void concreteCalendarDeclarationStillUsesOneIdColumn() throws SQLException {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("CREATE TABLE calendar_entry(stamp TIMESTAMP PRIMARY KEY, label VARCHAR(20))");
                stmt.execute("INSERT INTO calendar_entry VALUES(TIMESTAMP '2025-01-10 12:01:02.345', 'stored')");
            }

            final GregorianEntryDao entries = JdbcUtil.createDao(GregorianEntryDao.class, ds);
            final GregorianEntry entry = entries.list(Filters.isNotNull("stamp")).getFirst();
            final GregorianCalendar key = (GregorianCalendar) entry.getStamp().clone();
            assertEquals("stored", entries.getOrNull(key).getLabel());
            assertEquals(List.of(entry), entries.batchGet(List.of(key, entry.getStamp()), 1));
        }

        private static TimeOwner owner(final TimeEntry entry) {
            final TimeOwner owner = new TimeOwner();
            owner.setStamp(entry.getStamp());
            owner.setZoned(entry.getZoned());
            owner.setWorkDay(entry.getWorkDay());
            owner.setTick(entry.getTick());
            owner.setGain(entry.getGain());
            owner.setWeight(entry.getWeight());
            return owner;
        }
    }

    // Mutable key integration tests

    @Data
    @Table("mutable_item")
    public static class MutableItem {
        @Id
        private StringBuilder code;
        private AtomicInteger tenant;
        private StringBuffer tag;
        private AtomicLong marker;
        private AtomicBoolean active;
        private String label;
    }

    @Data
    @Table("mutable_item")
    public static class MutableComposite {
        @Id
        private AtomicInteger tenant;
        @Id
        private StringBuffer tag;
        private String label;
    }

    @Data
    @Table("mutable_item")
    public static class MutableFlag {
        @Id
        private AtomicBoolean active;
        private String label;
    }

    @Data
    @Table("mutable_owner")
    public static class MutableOwner {
        @Id
        private Long id;
        private StringBuilder code;
        private AtomicInteger tenant;
        private StringBuffer tag;
        private AtomicLong marker;
        private AtomicBoolean active;
        @JoinedBy("code")
        private List<MutableItem> byCode;
        @JoinedBy({ "tenant", "tag", "marker", "active" })
        private List<MutableItem> byFields;

        List<MutableItem> rows(final String property) {
            return property.equals("byCode") ? byCode : byFields;
        }
    }

    public interface MutableItemDao extends CrudDao<MutableItem, StringBuilder, MutableItemDao> {
    }

    public interface MutableCompositeDao extends CrudDao<MutableComposite, EntityId, MutableCompositeDao> {
    }

    public interface MutableFlagDao extends CrudDao<MutableFlag, AtomicBoolean, MutableFlagDao> {
    }

    public interface MutableOwnerDao extends CrudDao<MutableOwner, Long, MutableOwnerDao>, CrudJoinEntityHelper<MutableOwner, Long, MutableOwnerDao> {
    }

    @Nested
    @Tag("integration")
    class MutableKeyIntegrationTests {
        private final JdbcDataSource ds = new JdbcDataSource();
        private Connection keeper;
        private MutableItemDao items;

        @BeforeEach
        void createRows() throws SQLException {
            ds.setURL("jdbc:h2:mem:mutable_keys_" + System.nanoTime());
            keeper = ds.getConnection();
            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE mutable_item(code VARCHAR_IGNORECASE(20) PRIMARY KEY, tenant INT, tag VARCHAR_IGNORECASE(10), "
                        + "marker BIGINT, active BOOLEAN, label VARCHAR(20))");
                statement.execute("INSERT INTO mutable_item VALUES('original', 11, 'red', 101, TRUE, 'stored'), ('other', 12, 'red', 101, FALSE, 'different')");
            }
            items = JdbcUtil.createDao(MutableItemDao.class, ds);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 8 })
        void readsAndRefreshesUseTheStoredValueWithoutReplacingTheInputKey(final int batchSize) throws SQLException {
            final MutableItem first = item("original", "old");
            final MutableItem second = item("original", "another");
            final MutableItem alias = item("ORIGINAL", "alias");
            final MutableItem absent = item("absent", "missing");
            final StringBuilder key = alias.getCode();

            assertEquals("stored", items.get(key).get().getLabel());
            assertEquals(1, items.batchGet(List.of(first.getCode(), second.getCode(), key), batchSize).size());
            assertEquals(3, items.batchRefresh(List.of(first, second, alias, absent), List.of("label"), batchSize));
            assertSame(key, alias.getCode());
            assertEquals("ORIGINAL", key.toString());
            assertEquals(List.of("stored", "stored", "stored", "missing"), List.of(first.getLabel(), second.getLabel(), alias.getLabel(), absent.getLabel()));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 8 })
        void compositeIdsRetainTheirOriginalJdbcBindings(final int batchSize) throws SQLException {
            final MutableCompositeDao dao = JdbcUtil.createDao(MutableCompositeDao.class, ds);
            final MutableComposite first = composite(11, "red");
            final MutableComposite second = composite(11, "RED");
            final MutableComposite other = composite(12, "red");
            final AtomicInteger tenant = first.getTenant();
            final StringBuffer tag = second.getTag();

            assertEquals(2, dao.batchGet(List.of(id(11, "red"), id(11, "red"), id(11, "RED"), id(12, "red")), batchSize).size());
            assertEquals(3, dao.batchRefresh(List.of(first, second, other), List.of("label"), batchSize));
            assertSame(tenant, first.getTenant());
            assertSame(tag, second.getTag());
            assertEquals(List.of("stored", "stored", "different"), List.of(first.getLabel(), second.getLabel(), other.getLabel()));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void upsertPairsAliasesWithOneRowAndKeepsTheStoredKeys(final boolean composite) throws SQLException {
            final MutableItem first = item("original", "first");
            final MutableItem second = item("ORIGINAL", "second");
            if (composite) {
                second.setTag(new StringBuffer("RED"));
            }
            final List<String> match = composite ? List.of("tenant", "tag", "marker", "active") : List.of("code");
            final List<MutableItem> result = items.batchUpsert(List.of(first, second), match, 1);
            assertSame(result.getFirst(), result.getLast());
            assertEquals("original", result.getFirst().getCode().toString());
            assertEquals("red", result.getFirst().getTag().toString());
            assertEquals("second", items.get(first.getCode()).get().getLabel());
            assertEquals("different", items.get(new StringBuilder("other")).get().getLabel());
        }

        @ParameterizedTest
        @ValueSource(strings = { "byCode", "byFields" })
        void joinGroupsMatchFreshKeyObjectsAndKeepOwnersIndependent(final String property) throws SQLException {
            final MutableOwnerDao owners = JdbcUtil.createDao(MutableOwnerDao.class, ds);
            final MutableOwner first = owner("original", "red", 11);
            final MutableOwner alias = owner("ORIGINAL", "RED", 11);
            final MutableOwner second = owner("other", "red", 12);
            final MutableOwner absent = owner("missing", "blue", 11);
            owners.loadJoinEntities(List.of(first, alias, second, absent), property);
            assertEquals("stored", first.rows(property).getFirst().getLabel());
            assertEquals("stored", alias.rows(property).getFirst().getLabel());
            assertNotSame(first.rows(property), alias.rows(property));
            assertEquals("different", second.rows(property).getFirst().getLabel());
            assertTrue(absent.rows(property).isEmpty());
        }

        @Test
        void generatedMutableIdRevertsOnRollbackUnlessTheApplicationEditedIt() throws SQLException {
            JdbcUtil.executeUpdate(keeper, "CREATE SEQUENCE item_code");
            JdbcUtil.executeUpdate(keeper, "ALTER TABLE mutable_item ALTER COLUMN code SET DEFAULT NEXT VALUE FOR item_code");
            final MutableItem untouched = new MutableItem();
            untouched.setLabel("untouched");
            final MutableItem edited = new MutableItem();
            edited.setLabel("edited");
            final SqlTransaction transaction = JdbcUtil.beginTransaction(ds);
            try {
                items.batchInsert(List.of(untouched, edited));
                assertTrue(untouched.getCode().length() > 0);
                assertTrue(edited.getCode().length() > 0);
                edited.getCode().replace(0, edited.getCode().length(), "replacement");
            } finally {
                transaction.rollbackIfNotCommitted();
            }

            assertNull(untouched.getCode());
            assertEquals("replacement", edited.getCode().toString());
        }

        @Test
        void atomicBooleanIsOneColumnEvenThoughItHasBeanAccessors() throws SQLException {
            final MutableFlagDao flags = JdbcUtil.createDao(MutableFlagDao.class, ds);
            final MutableFlag row = flags.get(new AtomicBoolean(true)).get();
            assertEquals("stored", row.getLabel());
            assertEquals(2, flags.batchGet(List.of(new AtomicBoolean(true), new AtomicBoolean(true), new AtomicBoolean(false)), 1).size());
            final MutableFlag copy = new MutableFlag();
            copy.setActive(new AtomicBoolean(true));
            assertEquals(2, flags.batchRefresh(List.of(row, copy), List.of("label"), 2));
            assertEquals("stored", copy.getLabel());
        }

        private static MutableItem item(final String code, final String label) {
            final MutableItem item = new MutableItem();
            item.setCode(new StringBuilder(code));
            item.setTenant(new AtomicInteger(11));
            item.setTag(new StringBuffer("red"));
            item.setMarker(new AtomicLong(101));
            item.setActive(new AtomicBoolean(true));
            item.setLabel(label);
            return item;
        }

        private static MutableComposite composite(final int tenant, final String tag) {
            final MutableComposite key = new MutableComposite();
            key.setTenant(new AtomicInteger(tenant));
            key.setTag(new StringBuffer(tag));
            return key;
        }

        private static EntityId id(final int tenant, final String tag) {
            return EntityId.of("tenant", new AtomicInteger(tenant), "tag", new StringBuffer(tag));
        }

        private static MutableOwner owner(final String code, final String tag, final int tenant) {
            final MutableOwner owner = new MutableOwner();
            owner.setCode(new StringBuilder(code));
            owner.setTag(new StringBuffer(tag));
            owner.setTenant(new AtomicInteger(tenant));
            owner.setMarker(new AtomicLong(101));
            owner.setActive(new AtomicBoolean(tenant == 11));
            return owner;
        }
    }
}
