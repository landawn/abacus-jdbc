package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.GregorianCalendar;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Cache;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.parser.KryoParser;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.util.BiMap;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.ImmutableBiMap;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * Tests for DAO cache key identity, binding precision, result size/time bounds,
 * type-level annotation filter matching (including lazy regex compilation), and cache snapshot isolation.
 *
 * <p>NOTE: This outer class is loaded in a no-Kryo child JVM by {@link DaoCacheRuntimeCompatibilityTest};
 * keep all direct {@code com.esotericsoftware.kryo.*} references inside {@code @Nested} classes.</p>
 */
class DaoCacheKeyAndFilterTest extends TestBase {

    // ---- Binding precision & cache key serialization (no-Kryo safe outer class) ----

    public enum Code {
        FIRST, SECOND;

        @Override
        public String toString() {
            return "masked";
        }
    }

    @Table("cache_codes")
    public record CodeRow(@Id @Type(enumerated = EnumType.ORDINAL) Code id, String name) {
    }

    public interface CodeDao extends ReadOnlyCrudDao<CodeRow, Code, CodeDao> {
        @CacheResult(enabled = true)
        @Query("SELECT name FROM cache_codes WHERE id = :code")
        String findHidden(HiddenCode input) throws SQLException;

        @CacheResult(enabled = true)
        @Query("SELECT name FROM cache_codes WHERE id = :code")
        String findTransient(TransientCode input) throws SQLException;

        @CacheResult(enabled = true)
        default String getBinding(final List<Equal> conditions) {
            return ((DaoUtil.TypedParameter) conditions.getFirst().propValue()).bindingType().name();
        }
    }

    public record BindingTypes(Code byName, @Type(enumerated = EnumType.ORDINAL) Code byOrdinal) {
    }

    public record Lookup(Equal condition) {
    }

    @Table("cache_times")
    public record TimeRow(@Id Timestamp id, String name) {
    }

    public interface TimeDao extends ReadOnlyCrudDao<TimeRow, Timestamp, TimeDao> {
    }

    public record TimeKey(long tenant, Timestamp eventAt) {
    }

    public record PlainKey(long tenant, String code) {
    }

    public record HiddenCode(@JsonXmlField(ignore = true) int code) {
    }

    @JsonXmlConfig(ignoredFields = { "code" })
    public record HiddenByClass(int code) {
    }

    @JsonXmlConfig(ignoredFields = { "code" })
    public static class ParentKey {
        private int code;

        public int getCode() {
            return code;
        }

        public void setCode(final int code) {
            this.code = code;
        }
    }

    public static class InheritedKey extends ParentKey {
    }

    public record InputOnly(@JsonXmlField(direction = JsonXmlField.Direction.DESERIALIZE_ONLY) int code) {
    }

    public record Rounded(@JsonXmlField(numberFormat = "0") double amount) {
    }

    public record Renamed(@JsonXmlField(name = "amount") double value) {
    }

    public record RawKey(@JsonXmlField(isJsonRawValue = true) String value) {
    }

    public record DateFormattedKey(@JsonXmlField(dateFormat = "yyyy") Date value) {
    }

    public record ExplicitTypeKey(@JsonXmlField(type = "String") String value) {
    }

    @JsonXmlConfig(numberFormat = "0")
    public record RoundedKey(double value) {
    }

    @JsonXmlConfig(dateFormat = "yyyy")
    public record YearKey(Date value) {
    }

    @JsonXmlConfig
    public record DefaultKey(int value) {
    }

    @JsonXmlConfig
    public enum ConfiguredCode {
        FIRST, SECOND
    }

    public enum PartlyMaskedCode {
        FIRST, SECOND {
            @Override
            public String toString() {
                return "FIRST";
            }
        }
    }

    public record ConfiguredKey(ConfiguredCode code) {
    }

    public record PartlyMaskedKey(PartlyMaskedCode code) {
    }

    public static final class TransientCode {
        private transient int code;

        public TransientCode() {
        }

        TransientCode(final int code) {
            this.code = code;
        }

        public int getCode() {
            return code;
        }

        public void setCode(final int code) {
            this.code = code;
        }
    }

    @Table("cache_time_keys")
    public record KeyRow(@Id long tenant, @Id Timestamp eventAt, String name) {
    }

    public interface KeyDao extends ReadOnlyCrudDao<KeyRow, TimeKey, KeyDao> {
    }

    public record ArbitraryValue(Object id) {
    }

    private static String key(final Object arg) {
        return JdbcUtil.createCacheKey("items", "ItemDao.list", "1", new Object[] { arg }, JdbcUtil.logger);
    }

    /** A Seid of one property repeats it in transient fields, which would exclude an ordinary class from every key. */
    @Test
    void entityIdsTakePartInKeys() {
        final var single = com.landawn.abacus.util.EntityId.of("id", 1L);
        final var composite = com.landawn.abacus.util.EntityId.of("tenant", 1, "id", 2L);

        assertEquals(key(single), key(com.landawn.abacus.util.EntityId.of("id", 1L)));
        assertEquals(key(composite), key(com.landawn.abacus.util.EntityId.of("tenant", 1, "id", 2L)));
        assertDistinctKeys(single, com.landawn.abacus.util.EntityId.of("id", 2L));
        assertDistinctKeys(single, com.landawn.abacus.util.EntityId.of("id", 1));
        assertDistinctKeys(single, com.landawn.abacus.util.EntityId.of("code", 1L));
        assertDistinctKeys(composite, com.landawn.abacus.util.EntityId.of("tenant", 2, "id", 2L));
        assertDistinctKeys(List.of(single), List.of(com.landawn.abacus.util.EntityId.of("id", 2L)));
        assertDistinctKeys(com.landawn.abacus.util.EntityId.of("at", new Timestamp(5)), com.landawn.abacus.util.EntityId.of("at", new Timestamp(6)));
        assertNull(key(com.landawn.abacus.util.EntityId.of("id", mock(java.sql.Blob.class))));
    }

    private static void assertDistinctKeys(final Object first, final Object second) {
        final String firstKey = key(first);
        final String secondKey = key(second);
        assertNotNull(firstKey);
        assertNotNull(secondKey);
        assertNotEquals(firstKey, secondKey);
        assertEquals(firstKey, key(first));
    }

    @Test
    void undeclaredSerializerFailure_skipsTheCacheAndPreservesWrappedInterruption() {
        final Throwable failure = new java.lang.reflect.InvocationTargetException(new InterruptedException("serializer interrupted"));
        try (var parser = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parser.when(ParserFactory::isKryoParserAvailable).thenAnswer(call -> {
                throw new Throwable("undeclared failure");
            }).thenAnswer(call -> {
                throw failure;
            });
            assertNull(key("first"));
            assertFalse(Thread.currentThread().isInterrupted());
            assertNull(key("second"));
            assertTrue(Thread.interrupted());
        } finally {
            Thread.interrupted();
        }
        assertNotNull(key("retry"));
    }

    @Test
    void ambiguousTypedValuesBypassCachingWithoutCallingApplicationCode() {
        final Object value = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("The cache must not inspect this application value");
            }
        };
        final Object parameter = DaoUtil.TypedParameter.of(value, ParserUtil.getBeanInfo(ArbitraryValue.class).getPropInfo("id"));
        assertNull(key(Filters.eq("id", parameter)));
        assertNull(key(Filters.or(Filters.and(Filters.eq("id", 1), Filters.eq("id", parameter)), Filters.eq("id", 2))));
        assertNull(key(List.of(Filters.eq("id", parameter))));
        assertNull(key(new Lookup(Filters.eq("id", parameter))));
    }

    @Test
    void anIntentionalCacheBypassDoesNotReportASerializerFailure() throws Exception {
        final var blob = new javax.sql.rowset.serial.SerialBlob(new byte[] { 1, 2 });
        final AtomicInteger warnings = new AtomicInteger();
        try (StringReader input = new StringReader("text")) {
            FailingLogAppender.withLoggerFailingOn("Failed to generate cache key", warnings, () -> {
                assertNull(key(new ArbitraryValue(input)));
                assertNull(key(Map.of("id", new TransientCode(1))));
                assertNull(key(Map.of("data", blob)));
            });
            assertEquals(0, warnings.get());
            assertEquals('t', input.read());
            assertEquals(2, blob.length());
        } finally {
            blob.free();
        }
    }

    @Test
    void cacheKey_jsonFallbackKeepsArgumentPrecisionWithoutInspectingOpaqueConditions() throws IOException {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            final Timestamp first = Timestamp.valueOf("2025-02-03 04:05:06.000000001");
            final Timestamp second = Timestamp.valueOf("2025-02-03 04:05:06.000000002");
            verifyArgumentKeys(false, first, second);
            assertDistinctKeys(Code.FIRST, Code.SECOND);
            assertDistinctKeys(new Date(123), new Date(124));
            assertDistinctKeys(Filters.join("items", Filters.on(Filters.eq("id", first))), Filters.join("items", Filters.on(Filters.eq("id", second))));
            assertDistinctKeys(Filters.not(Filters.in("id", Filters.subQuery("orders", "id", Filters.eq("code", 1)))),
                    Filters.not(Filters.in("id", Filters.subQuery("orders", "id", Filters.eq("code", 1L)))));
            assertNotNull(key(Filters.in("id", new SubQuery("SELECT id FROM orders"))));
            assertNull(key(Filters.in("id", new SubQuery("SELECT id FROM orders WHERE state = ?", List.of("new")))));
        }
    }

    @Test
    void cacheKey_jsonFallbackBypassesLossyNestedArgumentsAndNonFinitePredicates() {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            assertNull(key(Map.of("outer", Map.of("inner", new Rounded(2.5)))));
            assertNull(key(Map.of(new HiddenCode(2), "value")));
            assertNull(key(Filters.between("score", Double.NaN, 1.0)));
            assertNull(key(Filters.between("score", 1.0f, Float.POSITIVE_INFINITY)));
            assertNull(key(Filters.in(List.of("id", "score"), List.of(List.of(1, Double.NaN)))));
            assertNull(key(Filters.in("id", List.of(new StringReader("value")))));
            assertNotNull(key(Filters.in(List.of("id", "score"), List.of(List.of(1, 2.0)))));
        }
    }

    @ParameterizedTest
    @MethodSource("jsonBindingPairs")
    void jsonFallbackTracksScalarTypesAndJdbcValuesOfTypedBindings(final Object first, final Object second) {
        final var property = ParserUtil.getBeanInfo(ArbitraryValue.class).getPropInfo("id");
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            assertDistinctKeys(DaoUtil.TypedParameter.of(first, property), DaoUtil.TypedParameter.of(second, property));
        }
    }

    private static Stream<Arguments> jsonBindingPairs() {
        return Stream.of(Arguments.of((byte) 1, (short) 1), Arguments.of('x', "x"), Arguments.of(true, "true"), Arguments.of(1.5f, 1.5d),
                Arguments.of(java.math.BigInteger.ONE, BigDecimal.ONE), Arguments.of(new UUID(0, 1), new UUID(0, 1).toString()),
                Arguments.of(new byte[] { 1, 2 }, new byte[] { 1, 3 }), Arguments.of(new java.sql.Date(1), new java.sql.Date(2)),
                Arguments.of(new java.sql.Time(1), new java.sql.Time(2)), Arguments.of(java.time.LocalDate.of(2025, 1, 1), java.time.LocalDate.of(2025, 1, 2)),
                Arguments.of(null, "null"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "com.fasterxml.jackson.annotation.JsonIgnore", "com.fasterxml.jackson.annotation.JsonFormat",
            "com.fasterxml.jackson.annotation.JsonRawValue", "com.alibaba.fastjson2.annotation.JSONField", "example.Unrelated" })
    void jsonFallbackRecognizesOptionalMappingAnnotationsByName(final String name) throws ReflectiveOperationException {
        // Only the runtime annotation name is part of this contract. Keep the optional libraries off the class path.
        final var annotation = new ByteBuddy().makeAnnotation()
                .name(name)
                .annotateType(AnnotationDescription.Builder.ofType(Retention.class).define("value", RetentionPolicy.RUNTIME).build())
                .make()
                .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
        final Class<?> bean = new ByteBuddy().subclass(Object.class)
                .defineProperty("code", int.class)
                .field(ElementMatchers.named("code"))
                .annotateField(AnnotationDescription.Builder.ofType(annotation).build())
                .make()
                .load(annotation.getClassLoader())
                .getLoaded();
        final Object value = bean.getConstructor().newInstance();
        assertTrue(ParserUtil.getBeanInfo(bean).getPropInfo("code").annotations.containsKey(annotation));

        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            assertEquals("example.Unrelated".equals(name), DaoImpl.cacheKeyArguments(new Object[] { value }) != null);
        }
    }

    @Test
    void jsonFallbackRejectsPropertiesAndFormattersThatCanHideDifferences() {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);

            assertDistinctKeys(new DefaultKey(1), new DefaultKey(2));
            assertNull(key(new RawKey("1")));
            assertNull(key(new DateFormattedKey(new Date(1))));
            assertNull(key(new ExplicitTypeKey("1")));
            assertNull(key(new RoundedKey(1.2)));
            assertNull(key(new YearKey(new Date(2))));
            assertNull(key(new ConfiguredKey(ConfiguredCode.FIRST)));
            assertNull(key(new PartlyMaskedKey(PartlyMaskedCode.FIRST)));
        }
    }

    @Test
    void jsonFallbackCountsContainerAndScalarValuesAcrossAllArguments() {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            // The container itself uses one of the 65,536 visits.
            final List<Integer> values = Collections.nCopies(65_535, 42);
            final Object[] normalized = DaoImpl.cacheKeyArguments(new Object[] { values });
            assertNotNull(normalized);
            assertEquals(values, normalized[0]);
            assertNull(DaoImpl.cacheKeyArguments(new Object[] { values, 1 }));
            assertNull(DaoImpl.cacheKeyArguments(new Object[] { values, null }));
        }
    }

    @Test
    void jsonFallbackCountsRowValueOperandsTowardsTheNestingLimit() {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            Object predicate = Filters.in(List.of("tenant", "id"), List.of(List.of(1, 2)));
            // At depth 14 the row and its values still fit within the 16-level traversal limit.
            for (int i = 0; i < 14; i++) {
                predicate = List.of(predicate);
            }

            assertNotNull(key(predicate));
            assertNull(key(List.of(predicate)));
            assertNull(key(List.of(List.of(predicate))));
        }
    }

    @ParameterizedTest
    @ValueSource(classes = { java.sql.ResultSet.class, Statement.class, Connection.class, java.sql.Blob.class, java.sql.Clob.class, java.sql.Array.class,
            java.sql.SQLXML.class, java.sql.Ref.class })
    void jdbcResourcesBypassCachingWithoutDriverCalls(final Class<?> type) {
        final Object resource = Mockito.mock(type);
        assertNull(key(resource));
        assertNull(key(List.of(resource)));
        assertNull(key(Filters.eq("resource", resource)));
        Mockito.verifyNoInteractions(resource);
    }

    @Test
    void cacheKey_resourceInPredicateBypassesCacheWithoutReadingOrClosingIt() throws IOException {
        verifyUnconsumedArguments();
    }

    @Tag("integration")
    @Test
    void typedIdLookupsKeepDistinctRowsAndCopyTimestampNanos() throws SQLException, IOException {
        verifyBindingKeys(true);
    }

    @Test
    void nestedBindingsDistinguishConversionsInKryoKeys() {
        final var props = ParserUtil.getBeanInfo(BindingTypes.class);
        final Object name = DaoUtil.TypedParameter.of(Code.FIRST, props.getPropInfo("byName"));
        final Object ordinal = DaoUtil.TypedParameter.of(Code.FIRST, props.getPropInfo("byOrdinal"));
        final var left = Filters.eq("id", name);
        final var right = Filters.eq("id", ordinal);

        assertDistinctKeys(name, ordinal);
        assertDistinctKeys(Filters.eq("item", List.of(name)), Filters.eq("item", List.of(ordinal)));
        assertDistinctKeys(Filters.eq("item", Map.of("code", name)), Filters.eq("item", Map.of("code", ordinal)));
        assertDistinctKeys(new Object[] { left }, new Object[] { right });
        assertDistinctKeys(List.of(left), List.of(right));
        assertDistinctKeys(Map.of("id", name), Map.of("id", ordinal));
        assertDistinctKeys(Optional.of(left), Optional.of(right));
        assertDistinctKeys(new Lookup(left), new Lookup(right));
        assertDistinctKeys(List.of(Filters.eq("id", DaoUtil.TypedParameter.of(null, props.getPropInfo("byName")))),
                List.of(Filters.eq("id", DaoUtil.TypedParameter.of(null, props.getPropInfo("byOrdinal")))));
    }

    private static void verifyUnconsumedArguments() throws IOException {
        final StringReader text = new StringReader("input");
        final ByteArrayInputStream bytes = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        // Both direct arguments and predicate values must reach JDBC at their initial positions.
        assertNull(key(Filters.eq("name", text)));
        assertNull(key(Filters.in("payload", List.of(bytes))));
        assertNull(key(text));
        assertNull(key(bytes));
        assertNull(key(Map.of("name", text)));
        assertNull(key(List.of(bytes)));
        assertNull(key(Optional.of(text)));
        assertNull(key(new Object[] { bytes }));
        assertNull(key(new ArbitraryValue(text)));
        assertEquals('i', text.read());
        assertEquals(1, bytes.read());
    }

    private static void verifyArgumentKeys(final boolean kryo, final Timestamp first, final Timestamp second) throws IOException {
        verifyUnconsumedArguments();
        final var property = ParserUtil.getBeanInfo(CodeRow.class).getPropInfo("id");

        assertDistinctKeys(first, second);
        assertDistinctKeys(List.of(first), List.of(second));
        assertDistinctKeys(Map.of("id", first), Map.of("id", second));
        assertDistinctKeys(first.toInstant(), second.toInstant());
        assertDistinctKeys(Filters.gt("id", 1), Filters.gt("id", 1L));
        assertDistinctKeys(Filters.between("id", 1, 2), Filters.between("id", 1, 2L));
        assertDistinctKeys(Criteria.builder().where(Filters.or(Filters.and(Filters.eq("id", 1)))).limit(2).build(),
                Criteria.builder().where(Filters.or(Filters.and(Filters.eq("id", 1L)))).limit(2).build());
        assertDistinctKeys(new PlainKey(1, "a"), new PlainKey(1, "b"));
        assertDistinctKeys(new Renamed(1.2), new Renamed(1.4));
        final var raw = ParserUtil.getBeanInfo(ArbitraryValue.class).getPropInfo("id");
        assertDistinctKeys(Filters.eq("id", DaoUtil.TypedParameter.of(new Date(1), raw)), Filters.eq("id", DaoUtil.TypedParameter.of(new Date(2), raw)));
        assertDistinctKeys(Filters.eq("id", DaoUtil.TypedParameter.of(Code.FIRST, property)),
                Filters.eq("id", DaoUtil.TypedParameter.of(Code.SECOND, property)));
        final List<Object> cyclic = new ArrayList<>();
        cyclic.add(cyclic);
        assertNull(key(cyclic));
        final Object[] loop = new Object[1];
        loop[0] = loop;
        assertNull(key(loop));
        assertDistinctKeys(first, second);
        if (!kryo) {
            assertNull(key(Calendar.getInstance()));
            assertNull(key(new HiddenCode(0)));
            assertNull(key(List.of(new HiddenByClass(1))));
            assertNull(key(new InheritedKey()));
            assertNull(key(new InputOnly(0)));
            assertNull(key(new Rounded(1.2)));
            assertNull(key(Filters.eq("code", new Rounded(1.4))));

            // A custom predicate is opaque. A speculative parameters() or propValue() call can
            // consume state the caller needs for the real query.
            final Equal opaque = new Equal("id", 2) {
                @Override
                public Object propValue() {
                    throw new AssertionError("An opaque predicate was inspected");
                }
            };
            assertNull(key(opaque));
            assertNull(key(Filters.or(Filters.eq("id", 1), opaque)));
        }
    }

    // Also called in the no-Kryo JVM by DaoCacheRuntimeCompatibilityTest.
    static void verifyBindingKeys(final boolean kryo) throws SQLException, IOException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:cache_binding_precision_" + UUID.randomUUID());
        final Timestamp first = Timestamp.valueOf("2020-01-01 12:01:01.123456789");
        final Timestamp second = Timestamp.valueOf("2020-01-01 12:01:01.123456790");
        verifyArgumentKeys(kryo, first, second);

        try (Connection conn = source.getConnection();
             Statement statement = conn.createStatement();
             JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope()) {
            statement.execute("CREATE TABLE cache_codes (id INT PRIMARY KEY, name VARCHAR(32))");
            statement.execute("INSERT INTO cache_codes VALUES (0, 'first'), (1, 'second')");
            statement.execute("CREATE TABLE cache_times (id TIMESTAMP(9) PRIMARY KEY, name VARCHAR(32))");
            statement.execute("INSERT INTO cache_times VALUES (TIMESTAMP '2020-01-01 12:01:01.123456789', 'first'),"
                    + " (TIMESTAMP '2020-01-01 12:01:01.123456790', 'second')");
            final CodeDao codes = JdbcUtil.createDao(CodeDao.class, source);

            // Both calls supply different JDBC values even when the default serializer omits the field.
            assertEquals("first", codes.findHidden(new HiddenCode(0)));
            assertEquals("second", codes.findHidden(new HiddenCode(1)));
            assertEquals("first", codes.findTransient(new TransientCode(0)));
            assertEquals("second", codes.findTransient(new TransientCode(1)));
            assertNull(key(List.of(new TransientCode(0))));
            assertNull(key(Map.of("param", new TransientCode(1))));

            // A condition inside a list used to lose the transient JDBC type when serialized by Kryo.
            final var props = ParserUtil.getBeanInfo(BindingTypes.class);
            final var byName = props.getPropInfo("byName");
            final var byOrdinal = props.getPropInfo("byOrdinal");
            assertNotEquals(byName.dbType.name(), byOrdinal.dbType.name());
            assertEquals(byName.dbType.name(), codes.getBinding(List.of(Filters.eq("id", DaoUtil.TypedParameter.of(Code.FIRST, byName)))));
            assertEquals(byOrdinal.dbType.name(), codes.getBinding(List.of(Filters.eq("id", DaoUtil.TypedParameter.of(Code.FIRST, byOrdinal)))));
            final TimeDao times = JdbcUtil.createDao(TimeDao.class, source);
            statement.execute("CREATE TABLE cache_time_keys (tenant BIGINT, event_at TIMESTAMP(9), name VARCHAR(32), PRIMARY KEY(tenant, event_at))");
            statement.execute("INSERT INTO cache_time_keys SELECT 1, id, name FROM cache_times");
            final KeyDao composite = JdbcUtil.createDao(KeyDao.class, source);
            final TimeKey key1 = new TimeKey(1, first);
            final TimeKey key2 = new TimeKey(1, second);
            if (kryo) {
                assertDistinctKeys(key1, key2);
            } else {
                // JSON would write the same milliseconds for both record components. No second getter call
                // is needed to decide that the enclosing bean or a list of these beans should bypass caching.
                assertNull(key(key1));
                assertNull(key(List.of(key2)));
            }
            assertEquals("first", composite.getOrNull(key1).name());
            assertEquals("second", composite.getOrNull(key2).name());
            assertEquals("first", composite.batchGet(List.of(key1)).getFirst().name());
            assertEquals("second", composite.batchGet(List.of(key2)).getFirst().name());

            // A parameterized subquery renders the SQL template alone. Its bound values must still
            // decide which database rows are returned, even in the optional no-Kryo configuration.
            final String subquery = "SELECT id FROM cache_codes WHERE id = ?";
            final var byFirstId = new InSubQuery("id", new SubQuery(subquery, List.of(0)));
            final var bySecondId = new InSubQuery("id", new SubQuery(subquery, List.of(1)));
            assertEquals(byFirstId.toString(), bySecondId.toString());
            if (!kryo) {
                assertNull(key(byFirstId));
                assertNull(key(Criteria.builder().where(bySecondId).build()));
            }
            assertEquals("first", codes.list(byFirstId).getFirst().name());
            assertEquals("second", codes.list(bySecondId).getFirst().name());

            // The generated IN conditions have identical text. The database binds distinct ordinals.
            assertEquals("first", codes.batchGet(List.of(Code.FIRST)).getFirst().name());
            assertEquals("second", codes.batchGet(List.of(Code.SECOND)).getFirst().name());
            assertEquals("first", times.batchGet(List.of(first)).getFirst().name());
            assertEquals("second", times.batchGet(List.of(second)).getFirst().name());
            assertEquals("first", times.getOrNull(first).name());
            final TimeRow original = times.getOrNull(second);
            assertEquals("second", original.name());
            if (kryo) {
                // A caller changing a mutable record component cannot corrupt the cached copy.
                original.id().setNanos(1);
            }

            // Delete outside the DAO to prove these are real cache hits, including the copied timestamp ID.
            statement.execute("DELETE FROM cache_codes");
            statement.execute("DELETE FROM cache_times");
            assertEquals("second", codes.batchGet(List.of(Code.SECOND)).getFirst().name());
            assertEquals("second", times.batchGet(List.of(second)).getFirst().name());
            final TimeRow cached = times.getOrNull(second);
            assertEquals("second", cached.name());
            if (kryo) {
                assertEquals(second, cached.id());
                assertNotSame(original.id(), cached.id());
            }
        }
    }

    // ---- Kryo cache-key serialization (isolated from no-Kryo outer class) ----

    @Nested
    class KryoKeys {
        private static final class RegisteredInput extends java.io.InputStream {
            @Override
            public int read() {
                throw new AssertionError("The cache key must not read the input");
            }
        }

        @Test
        void registeredInputsInMapsBypassCachingWithoutBeingRead() {
            final var parser = ParserFactory.createKryoParser();
            parser.register(RegisteredInput.class, 2_000_031);
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { Map.of("data", new RegisteredInput()) }));
        }

        @Test
        void anOpaqueRegistrationTableSkipsGraphKeysButKeepsTimestampPrecision() {
            // Simulate a resolver whose registrations cannot be enumerated. Its ordinary Kryo operations still work.
            final var resolver = Mockito.mock(com.esotericsoftware.kryo.ClassResolver.class,
                    AdditionalAnswers.delegatesTo(new com.esotericsoftware.kryo.util.DefaultClassResolver()));
            final KryoParser parser = parserFor(new com.esotericsoftware.kryo.Kryo(resolver, null));

            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(1) }));
            final String first = DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000001") });
            assertNotNull(first);
            assertNotEquals(first, DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000002") }));
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { Map.of("id", new TransientCode(2)) }));
        }

        @ParameterizedTest
        @ValueSource(strings = { "1969-12-31 23:59:59.999999999", "2024-02-29 10:12:13.000000001" })
        void timestampAdapter_roundTripsTheFullFractionAcrossTheEpoch(final String dateTime) {
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            final Timestamp value = Timestamp.valueOf(dateTime);
            assertNotNull(DaoImpl.serializeCacheKey(parserFor(kryo), new Object[] { value }));

            try (com.esotericsoftware.kryo.io.Output output = new com.esotericsoftware.kryo.io.Output(32)) {
                kryo.writeObject(output, value);
                try (com.esotericsoftware.kryo.io.Input input = new com.esotericsoftware.kryo.io.Input(output.toBytes())) {
                    final Timestamp copy = kryo.readObject(input, Timestamp.class);
                    assertEquals(value, copy);
                    assertEquals(value.getNanos(), copy.getNanos());
                    assertNotSame(value, copy);
                }
            }
        }

        @Test
        void keyAdapters_refuseToDeserializeKeysAndTheirWriteOnlyComponents() {
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            final KryoParser parser = parserFor(kryo);
            assertNotNull(DaoImpl.serializeCacheKey(parser, new Object[] { "key" }));
            final ArgumentCaptor<com.esotericsoftware.kryo.KryoSerializable> captured = ArgumentCaptor
                    .forClass(com.esotericsoftware.kryo.KryoSerializable.class);
            Mockito.verify(parser).serialize(captured.capture());

            try (com.esotericsoftware.kryo.io.Input input = new com.esotericsoftware.kryo.io.Input(new byte[0])) {
                assertThrows(UnsupportedOperationException.class, () -> captured.getValue().read(kryo, input));
                assertThrows(UnsupportedOperationException.class, () -> kryo.readObject(input, DaoUtil.TypedParameter.class));
                assertThrows(UnsupportedOperationException.class, () -> kryo.readObject(input, RegisteredInput.class));
                assertEquals(0, input.position());
            }
        }

        @Test
        void uuidArguments_getDistinctKeysWithoutJavaUtilOpenedToReflection() {
            // Kryo installs no serializer for UUID, and its field serializer needs java.util opened to reflection: no key was
            // built (a warning per call, and the call was never cached), also for a UUID in a list, a map or a condition.
            final UUID first = new UUID(1, 2);
            final UUID second = new UUID(1, 3);

            assertDistinctKeys(first, second);
            assertEquals(key(first), key(new UUID(1, 2)));
            assertDistinctKeys(List.of(first), List.of(second));
            assertDistinctKeys(new ArrayList<>(List.of(first, second)), new ArrayList<>(List.of(second, first)));
            assertDistinctKeys(Map.of("id", first), Map.of("id", second));
            assertDistinctKeys(Optional.of(first), Optional.of(second));
            assertDistinctKeys(new Object[] { first }, new Object[] { second });
            assertDistinctKeys(Filters.eq("id", first), Filters.eq("id", second));
            assertDistinctKeys(Filters.in("id", List.of(first, second)), Filters.in("id", List.of(second, first)));
            assertDistinctKeys(new ArbitraryValue(first), new ArbitraryValue(second));
            // A UUID and its text are different JDBC parameters.
            assertDistinctKeys(first, first.toString());
        }

        @Test
        void uuidAdapter_roundTripsAndKeepsAnApplicationSerializer() {
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            final UUID value = new UUID(-1, Long.MIN_VALUE);
            assertNotNull(DaoImpl.serializeCacheKey(parserFor(kryo), new Object[] { value }));

            try (com.esotericsoftware.kryo.io.Output output = new com.esotericsoftware.kryo.io.Output(32)) {
                kryo.writeObject(output, value);
                try (com.esotericsoftware.kryo.io.Input input = new com.esotericsoftware.kryo.io.Input(output.toBytes())) {
                    assertEquals(value, kryo.readObject(input, UUID.class));
                }
            }

            final com.esotericsoftware.kryo.Kryo registered = new com.esotericsoftware.kryo.Kryo();
            final var custom = new com.esotericsoftware.kryo.serializers.DefaultSerializers.UUIDSerializer();
            registered.register(UUID.class, custom);
            assertNotNull(DaoImpl.serializeCacheKey(parserFor(registered), new Object[] { value }));
            assertSame(custom, registered.getSerializer(UUID.class));
        }

        /** A driver's date class with a time zone of its own, like pgjdbc's PGTimestamp. */
        private static final class ZonedTimestamp extends Timestamp {
            private static final long serialVersionUID = 1L;
            private final String zone;

            ZonedTimestamp(final long time, final int nanos, final String zone) {
                super(time);
                setNanos(nanos);
                this.zone = zone;
            }

            @Override
            public String toString() {
                return super.toString() + zone;
            }
        }

        private static final class ZonedTime extends java.sql.Time {
            private static final long serialVersionUID = 1L;

            ZonedTime(final long time) {
                super(time);
            }
        }

        @Test
        void driverDateSubclassesBypassCachingInsteadOfSharingTheKeyOfTheirMilliseconds() {
            // Kryo wrote getTime() alone, so these three had one key and the later calls were served the first one's rows.
            for (final Timestamp value : List.of(new ZonedTimestamp(1000, 1, "Z"), new ZonedTimestamp(1000, 2, "Z"), new ZonedTimestamp(1000, 1, "+09"))) {
                assertNull(key(value));
                assertNull(key(List.of(value)));
                assertNull(key(new ArbitraryValue(value)));
            }
            assertNull(key(Map.of("at", new ZonedTime(1000))));

            // The JDBC classes themselves are still keyed.
            assertDistinctKeys(new java.sql.Date(0), new java.sql.Date(1));
            assertDistinctKeys(List.of(Map.of("at", new java.sql.Time(0))), List.of(Map.of("at", new java.sql.Time(1))));
            assertDistinctKeys(new ArbitraryValue(new java.sql.Date(0)), new ArbitraryValue(new java.sql.Date(1)));
            final Timestamp plain = new Timestamp(1000);
            plain.setNanos(1);
            assertDistinctKeys(new ArbitraryValue(plain), new ArbitraryValue(new Timestamp(1000)));
        }

        @Test
        void aClassOnlyRegistrationDoesNotMakeADateSubclassSafe() {
            final var parser = ParserFactory.createKryoParser();
            parser.register(ZonedTimestamp.class);

            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new ZonedTimestamp(1000, 1, "Z") }));
            assertNotNull(DaoImpl.serializeCacheKey(parser, new Object[] { new java.sql.Date(1000) }));
        }

        @Test
        void keyAdapters_preserveCustomBindingAndNullAwareDateSerializers() {
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            final com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer dates = new com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer();
            dates.setAcceptsNull(true);
            final var bindings = Mockito.mock(com.esotericsoftware.kryo.Serializer.class);
            kryo.register(Timestamp.class, dates);
            kryo.register(DaoUtil.TypedParameter.class, bindings);

            assertNotNull(DaoImpl.serializeCacheKey(parserFor(kryo), new Object[] { "key" }));
            assertSame(dates, kryo.getSerializer(Timestamp.class));
            assertSame(bindings, kryo.getSerializer(DaoUtil.TypedParameter.class));
        }

        private static KryoParser parserFor(final com.esotericsoftware.kryo.Kryo kryo) {
            kryo.setRegistrationRequired(false);
            final KryoParser parser = Mockito.mock(KryoParser.class);
            Mockito.doAnswer(call -> {
                final com.esotericsoftware.kryo.KryoSerializable k = call.getArgument(0);
                try (com.esotericsoftware.kryo.io.Output output = new com.esotericsoftware.kryo.io.Output(128, -1)) {
                    k.write(kryo, output);
                    return java.util.Base64.getEncoder().encodeToString(output.toBytes());
                } finally {
                    kryo.reset();
                }
            }).when(parser).serialize(ArgumentMatchers.any());
            return parser;
        }

        @ParameterizedTest
        @ValueSource(strings = { "class", "id", "warm" })
        void classRegistrationDoesNotMakeOmittedFieldsSafe(final String mode) {
            final var parser = ParserFactory.createKryoParser();
            final TransientCode code = new TransientCode(1);
            switch (mode) {
                case "class" -> parser.register(TransientCode.class);
                case "id" -> parser.register(TransientCode.class, 2_000_030);
                case "warm" -> parser.serialize(code);
                default -> throw new AssertionError(mode);
            }

            // Class registration creates the default field serializer before the DAO installs its defaults.
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new ArbitraryValue(List.of(code)) }));
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(2) }));
            assertNotNull(DaoImpl.serializeCacheKey(parser, new Object[] { new PlainKey(1L, "ok") }));
        }

        @Test
        void anExplicitSerializerCanIncludeTransientProperties() {
            final var parser = ParserFactory.createKryoParser();
            parser.register(TransientCode.class, new com.esotericsoftware.kryo.Serializer<TransientCode>() {
                @Override
                public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final TransientCode value) {
                    output.writeInt(value.getCode());
                }

                @Override
                public TransientCode read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input,
                        final Class<? extends TransientCode> type) {
                    return new TransientCode(input.readInt());
                }
            });
            final String k = DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(0) });
            assertNotNull(k);
            assertNotEquals(k, DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(1) }));
        }
    }

    // ---- Cache key identity across DataSources and DAO interfaces ----

    public static class IdentityUser {
        @Id
        private long id;
        private String name;
        private String email;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }
    }

    @Table("identity_user")
    public static class IdentityUserSummary {
        @Id
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface IdentityUserDao extends ReadOnlyCrudDao<IdentityUser, Long, IdentityUserDao> {
        @Query("SELECT name FROM identity_user WHERE id = :id")
        String findName(@Bind("id") long id) throws SQLException;

        @CacheResult(enabled = true)
        @Query("SELECT name FROM identity_user WHERE id = :id")
        String findCachedName(@Bind("id") long id) throws SQLException;
    }

    public interface IdentityUserSummaryDao extends ReadOnlyCrudDao<IdentityUserSummary, Long, IdentityUserSummaryDao> {
    }

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class KeyIdentity {
        private com.zaxxer.hikari.HikariDataSource dsA;
        private com.zaxxer.hikari.HikariDataSource dsB;

        @BeforeAll
        void setUp() throws SQLException {
            dsA = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:cache_key_identity_a;DB_CLOSE_DELAY=-1", "sa", "");
            dsB = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:cache_key_identity_b;DB_CLOSE_DELAY=-1", "sa", "");
            init(dsA, "alice-A");
            init(dsB, "alice-B");
        }

        private void init(final DataSource ds, final String name) throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS identity_user");
                st.execute("CREATE TABLE identity_user (id BIGINT PRIMARY KEY, name VARCHAR(64), email VARCHAR(64))");
                st.execute("INSERT INTO identity_user (id, name, email) VALUES (1, '" + name + "', '" + name + "@example.com')");
            }
        }

        @AfterAll
        void tearDown() {
            dsA.close();
            dsB.close();
        }

        @Test
        void threadLocalCacheScopeKeepsDataSourcesApart() throws SQLException {
            final IdentityUserDao daoA = JdbcUtil.createDao(IdentityUserDao.class, dsA);
            final IdentityUserDao daoB = JdbcUtil.createDao(IdentityUserDao.class, dsB);

            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals("alice-A", daoA.findName(1));
                assertEquals("alice-B", daoB.findName(1));
                assertEquals("alice-A", daoA.getOrNull(1L).getName());
                assertEquals("alice-B", daoB.getOrNull(1L).getName());

                // Each DAO is still served from the scope's cache.
                assertEquals("alice-A", daoA.findName(1));
                assertEquals("alice-B", daoB.findName(1));
            }
        }

        @Test
        void cacheSharedThroughCreationOptionsKeepsDataSourcesApart() throws SQLException {
            final Jdbc.DaoCache sharedCache = Jdbc.DaoCache.createByMap();
            final IdentityUserDao daoA = JdbcUtil.createDao(IdentityUserDao.class, dsA, JdbcUtil.DaoCreationOptions.builder().cache(sharedCache).build());
            final IdentityUserDao daoB = JdbcUtil.createDao(IdentityUserDao.class, dsB, JdbcUtil.DaoCreationOptions.builder().cache(sharedCache).build());

            assertEquals("alice-A", daoA.findCachedName(1));
            assertEquals("alice-B", daoB.findCachedName(1));
            assertEquals("alice-A", daoA.findCachedName(1));
            assertEquals("alice-B", daoB.findCachedName(1));
            assertEquals(2, ((Jdbc.DaoCacheByMap) sharedCache).cache().size());
        }

        @Test
        void threadLocalCacheScopeKeepsDaoInterfacesApart() throws SQLException {
            final IdentityUserDao userDao = JdbcUtil.createDao(IdentityUserDao.class, dsA);
            final IdentityUserSummaryDao summaryDao = JdbcUtil.createDao(IdentityUserSummaryDao.class, dsA);

            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals("alice-A@example.com", userDao.getOrNull(1L).getEmail());

                final Object summary = summaryDao.getOrNull(1L);
                assertEquals(IdentityUserSummary.class, summary.getClass());
                assertEquals("alice-A", ((IdentityUserSummary) summary).getName());
                assertNull(userDao.getOrNull(2L));
            }
        }
    }

    // ---- Result size and expiration bounds ----

    private static final AtomicInteger boundedCalls = new AtomicInteger();

    public static class BoundedValue {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    static List<String> boundedValues(final int size) {
        final List<String> list = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            list.add("v" + i);
        }
        return list;
    }

    public interface ZeroLifetimeDao extends NonUpdateCrudDao<BoundedValue, Long, ZeroLifetimeDao> {
        @CacheResult(enabled = true, maxLiveTimeMillis = 0)
        default int findValue() {
            return boundedCalls.incrementAndGet();
        }
    }

    @Cache
    @CacheResult(enabled = true, filter = "findValue", maxIdleTimeMillis = 0)
    public interface ZeroIdleDao extends NonUpdateCrudDao<BoundedValue, Long, ZeroIdleDao> {
        default int findValue() {
            return boundedCalls.incrementAndGet();
        }
    }

    public interface BoundedDao extends NonUpdateCrudDao<BoundedValue, Long, BoundedDao> {
        @CacheResult(enabled = true, minSize = 2, maxSize = 3)
        default List<String> getList(final int size) {
            boundedCalls.incrementAndGet();
            return boundedValues(size);
        }

        @CacheResult(enabled = true, minSize = 2, maxSize = 3)
        default Map<String, Integer> getMap(final int size) {
            boundedCalls.incrementAndGet();
            final Map<String, Integer> map = new LinkedHashMap<>();
            for (int i = 0; i < size; i++) {
                map.put("k" + i, i);
            }
            return map;
        }

        @CacheResult(enabled = true, minSize = 2, maxSize = 3)
        default String[] getArray(final int size) {
            boundedCalls.incrementAndGet();
            return boundedValues(size).toArray(new String[0]);
        }

        @CacheResult(enabled = true, minSize = 2, maxSize = 3)
        default byte[] getBytes(final int size) {
            boundedCalls.incrementAndGet();
            return new byte[size];
        }
    }

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class ResultSizeBounds {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private BoundedDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:cache_result_size_bounds", "sa", "");
            dao = JdbcUtil.createDao(BoundedDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
        }

        @BeforeEach
        void resetCalls() {
            boundedCalls.set(0);
        }

        private int bodyRunsForTwoCalls(final int size, final IntFunction<Object> method) {
            boundedCalls.set(0);
            method.apply(size);
            method.apply(size);
            return boundedCalls.get();
        }

        @Test
        void defaultCacheRejectsZeroTimeLimitsBeforeTheFirstCall() {
            assertTrue(assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ZeroLifetimeDao.class, dataSource)).getMessage()
                    .contains("maxLiveTimeMillis"));
            assertTrue(assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ZeroIdleDao.class, dataSource)).getMessage()
                    .contains("maxIdleTimeMillis"));
            try (Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(4, 0)) {
                final var options = JdbcUtil.DaoCreationOptions.builder().cache(cache).build();
                assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ZeroLifetimeDao.class, dataSource, options));
            }
            assertEquals(0, boundedCalls.get());
        }

        @Test
        void suppliedMapCacheCanIgnoreZeroTimeLimits() {
            final var options = JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build();
            final ZeroLifetimeDao live = JdbcUtil.createDao(ZeroLifetimeDao.class, dataSource, options);
            final ZeroIdleDao idle = JdbcUtil.createDao(ZeroIdleDao.class, dataSource, options);
            assertEquals(1, live.findValue());
            assertEquals(1, live.findValue());
            assertEquals(2, idle.findValue());
            assertEquals(2, idle.findValue());
        }

        @Test
        void collectionResultsAreBounded() {
            assertEquals(2, bodyRunsForTwoCalls(1, dao::getList), "below minSize");
            assertEquals(1, bodyRunsForTwoCalls(2, dao::getList), "within bounds");
            assertEquals(2, bodyRunsForTwoCalls(4, dao::getList), "above maxSize");
        }

        @Test
        void mapResultsAreBoundedByTheirEntryCount() {
            assertEquals(2, bodyRunsForTwoCalls(1, dao::getMap), "below minSize");
            assertEquals(1, bodyRunsForTwoCalls(3, dao::getMap), "within bounds");
            assertEquals(2, bodyRunsForTwoCalls(4, dao::getMap), "above maxSize");
        }

        @Test
        void objectArrayResultsAreBoundedByTheirLength() {
            assertEquals(2, bodyRunsForTwoCalls(1, dao::getArray), "below minSize");
            assertEquals(1, bodyRunsForTwoCalls(2, dao::getArray), "within bounds");
            assertEquals(2, bodyRunsForTwoCalls(4, dao::getArray), "above maxSize");
        }

        @Test
        void primitiveArrayResultsAreSingleValuesAndNotBounded() {
            assertEquals(1, bodyRunsForTwoCalls(1, dao::getBytes), "shorter than minSize");
            assertEquals(1, bodyRunsForTwoCalls(100, dao::getBytes), "longer than maxSize");
        }
    }

    // ---- Type-level @CacheResult / @RefreshCache filter resolution ----

    public static class FilterRow {
        @Id
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @CacheResult(enabled = true, filter = { "findInherited", "findOptedOut" })
    @RefreshCache(filter = "addRow")
    public interface BaseFilterRowDao<TD extends BaseFilterRowDao<TD>> extends NonUpdateCrudDao<FilterRow, Long, TD> {
        @Query("SELECT COUNT(*) FROM filter_row")
        int findInheritedCount() throws SQLException;

        @Query("SELECT COUNT(*) FROM filter_row")
        int findOptedOutCount() throws SQLException;

        @Query("SELECT COUNT(*) FROM filter_row")
        int findOwnCount() throws SQLException;

        @Query("INSERT INTO filter_row (id, name) VALUES (:id, :name)")
        void addRow(@Bind("id") long id, @Bind("name") String name) throws SQLException;
    }

    @CacheResult(enabled = true, filter = "findOwn")
    @RefreshCache(filter = "insertNothing")
    public interface FilterRowDao extends OptOutFilterRowDao, BaseFilterRowDao<FilterRowDao> {
    }

    @CacheResult(enabled = false, filter = "findOptedOut")
    public interface OptOutFilterRowDao {
    }

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class TypeLevelFilter {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private FilterRowDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:cache_type_level_filter;DB_CLOSE_DELAY=-1", "sa",
                    "");
        }

        @BeforeEach
        void resetTableAndCache() throws SQLException {
            dao = JdbcUtil.createDao(FilterRowDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            try (Connection conn = dataSource.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS filter_row");
                st.execute("CREATE TABLE filter_row (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                st.execute("INSERT INTO filter_row (id, name) VALUES (1, 'a')");
            }
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
        }

        private void execute(final String sql) throws SQLException {
            try (Connection conn = dataSource.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }

        @Test
        void superInterfaceAnnotationAppliesToTheMethodsOnlyItsFilterMatches() throws SQLException {
            assertEquals(1, dao.findInheritedCount());
            execute("INSERT INTO filter_row (id, name) VALUES (2, 'b')");
            assertEquals(1, dao.findInheritedCount(), "cached through the super-interface's @CacheResult");
        }

        @Test
        void ownAnnotationStillApplies() throws SQLException {
            assertEquals(1, dao.findOwnCount());
            execute("INSERT INTO filter_row (id, name) VALUES (2, 'b')");
            assertEquals(1, dao.findOwnCount());
        }

        @Test
        void firstMatchingDisabledAnnotationOptsOut() throws SQLException {
            assertEquals(1, dao.findOptedOutCount());
            execute("INSERT INTO filter_row (id, name) VALUES (2, 'b')");
            assertEquals(2, dao.findOptedOutCount());
        }

        @Test
        void superInterfaceRefreshCacheAppliesToTheMethodsOnlyItsFilterMatches() throws SQLException {
            assertEquals(1, dao.findOwnCount());
            dao.addRow(2, "b");
            assertEquals(2, dao.findOwnCount(), "addRow must invalidate through the super-interface's @RefreshCache");
        }
    }

    // ---- Type-level filter lazy regex compilation ----

    static final List<String> lazyRegexHandledMethods = new CopyOnWriteArrayList<>();

    @Table("lazy_filter_row")
    public static class LazyFilterRow {
        @Id
        private long id;
        private int a;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public int getA() {
            return a;
        }

        public void setA(final int a) {
            this.a = a;
        }
    }

    public static class RecordingHandler implements Jdbc.Handler<DaoBase> {
        @Override
        public void beforeInvoke(final DaoBase proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            lazyRegexHandledMethods.add(methodSignature._1.getName());
        }
    }

    @Handler(filter = { "zzzNoSuchMethod", ".*", "get(" })
    @PerfLog(filter = { ".*", "get(" })
    @SqlLogEnabled(filter = { ".*", "[" })
    @CacheResult(enabled = false, filter = { ".*", "count(" })
    @RefreshCache(filter = { ".*", "update(" })
    public interface UnreachedInvalidEntryDao extends NonUpdateCrudDao<LazyFilterRow, Long, UnreachedInvalidEntryDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;
    }

    @PerfLog(filter = { "countRows", "(" })
    public interface ReachedInvalidEntryDao extends Dao<LazyFilterRow, ReachedInvalidEntryDao> {
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;
    }

    @Handler(impl = RecordingHandler.class, filter = { "zzzNoSuchMethod", "count[A-Z].*", "LISTC" })
    public interface OrderedEntryDao extends Dao<LazyFilterRow, OrderedEntryDao> {
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;

        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int listCount() throws SQLException;

        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int selectRows() throws SQLException;
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class TypeLevelFilterLazyRegex {
        private final JdbcDataSource h2 = new JdbcDataSource();
        private Connection keeper;

        @BeforeAll
        void setUp() throws SQLException {
            h2.setURL("jdbc:h2:mem:lazy_filter_regex_" + UUID.randomUUID());
            keeper = h2.getConnection();

            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE lazy_filter_row (id BIGINT PRIMARY KEY, a INT)");
                st.execute("INSERT INTO lazy_filter_row (id, a) VALUES (1, 1)");
            }
        }

        @AfterAll
        void tearDown() throws SQLException {
            keeper.close();
        }

        @BeforeEach
        void clear() {
            lazyRegexHandledMethods.clear();
        }

        @Test
        void unreachedInvalidRegexEntriesDoNotFailCreateDao() throws SQLException {
            final UnreachedInvalidEntryDao dao = assertDoesNotThrow(() -> JdbcUtil.createDao(UnreachedInvalidEntryDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build()));

            assertEquals(1, dao.countRows());
        }

        @Test
        void reachedInvalidRegexEntryStillFailsCreateDao() {
            final Throwable e = assertThrows(Throwable.class, () -> JdbcUtil.createDao(ReachedInvalidEntryDao.class, h2));

            assertTrue(hasCause(e, PatternSyntaxException.class), String.valueOf(e));
        }

        @Test
        void prefixAndRegexEntriesAreTestedInOrder() throws SQLException {
            final OrderedEntryDao dao = JdbcUtil.createDao(OrderedEntryDao.class, h2);

            assertEquals(1, dao.countRows());
            assertEquals(1, dao.listCount());
            assertEquals(1, dao.selectRows());

            assertEquals(List.of("countRows", "listCount"), lazyRegexHandledMethods);
        }

        private boolean hasCause(Throwable e, final Class<? extends Throwable> type) {
            for (; e != null; e = e.getCause()) {
                if (type.isInstance(e)) {
                    return true;
                }
            }
            return false;
        }
    }

    // ---- Cache snapshot isolation (Kryo & JSON) ----

    private interface SnapshotSource extends DataSource {
        Object load();
    }

    public interface GroupDao<T, M, D extends GroupDao<T, M, D>> extends NonUpdateCrudDao<SnapshotRow, Long, D> {
        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<M> getCounts(final String key) {
            return (List<M>) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<List<T>[]> getGroups(final String key) {
            return (List<List<T>[]>) ((SnapshotSource) dataSource()).load();
        }
    }

    public interface SnapshotDao extends GroupDao<SnapshotRow, Map<String, Long>, SnapshotDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Object getKryo(final String key) {
            return ((SnapshotSource) dataSource()).load();
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getJson(final String key) {
            return ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Optional<Timestamp>> getTimes(final String key) {
            return (Map<String, Optional<Timestamp>>) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default StringMap<NamedSnapshotRow> getRowsByName(final String key) {
            return (StringMap<NamedSnapshotRow>) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Long, String> getLabels(final String key) {
            return (Map<Long, String>) ((SnapshotSource) dataSource()).load();
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON, minSize = 2)
        default Dataset getPage(final String key) {
            return (Dataset) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ImmutableSet<Timestamp>> getSets(final String key) {
            return (List<ImmutableSet<Timestamp>>) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ImmutableMap<Integer, Timestamp>> getMaps(final String key) {
            return (List<ImmutableMap<Integer, Timestamp>>) ((SnapshotSource) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ConcurrentSkipListMap<Integer, Calendar> getEvents(final String key) {
            return (ConcurrentSkipListMap<Integer, Calendar>) ((SnapshotSource) dataSource()).load();
        }
    }

    public static class SnapshotRow {
        @Id
        public Long id;
    }

    public static class NamedSnapshotRow extends SnapshotRow {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private enum SnapshotDay {
        MONDAY
    }

    public record SnapshotNode(List<Object> children) {
    }

    public static final class RequiredValues extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        RequiredValues(final String first, final String second) {
            super(List.of(first, second));
        }
    }

    public static final class CustomSet<T> extends TreeSet<T> {
        private static final long serialVersionUID = 1L;

        public CustomSet() {
        }

        CustomSet(final Comparator<? super T> comparator) {
            super(comparator);
        }
    }

    public static final class StringMap<V> extends LinkedHashMap<String, V> {
        private static final long serialVersionUID = 1L;
    }

    public static final class CustomMap<K, V> extends TreeMap<K, V> {
        private static final long serialVersionUID = 1L;
    }

    public record Reading(Timestamp timestamp, List<Integer> samples) {
        public Reading {
            if (samples.isEmpty()) {
                throw new IllegalArgumentException("readings require at least one sample");
            }
        }
    }

    private static final class ContainerLoader extends ClassLoader {
        ContainerLoader(final ClassLoader parent) {
            super(parent);
        }

        Class<?> defineReadings() throws IOException {
            final String name = Readings.class.getName();
            try (var input = Readings.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
                assertNotNull(input);
                final byte[] bytes = input.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            }
        }

        @Override
        protected Class<?> findClass(final String name) throws ClassNotFoundException {
            return Readings.class.getClassLoader().loadClass(name);
        }
    }

    public static final class Readings extends ImmutableCollection<Reading> {
        private byte code = -2;
        private char unit = '\u03bb';
        private short limit = 32000;
        private long version = 9_000_000_000L;
        private float scale = 3.25f;
        private double offset = -0.125d;

        Readings(final List<Reading> readings) {
            super(readings);
        }
    }

    @Nested
    class SnapshotCopy {
        private final SnapshotSource source = mock(SnapshotSource.class);
        private SnapshotDao dao;

        @BeforeEach
        void setUp() throws SQLException {
            when(source.getConnection()).thenThrow(new AssertionError("default methods must not open a connection"));
            final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build();
            dao = JdbcUtil.createDao(SnapshotDao.class, source, dialect);
        }

        @Test
        void kryo_customImmutableCollection_keepsPrimitiveStateAndIsolatesMutableRecordComponents() {
            final Timestamp stamp = Timestamp.valueOf("2024-05-06 07:08:09.123456789");
            final Reading reading = new Reading(stamp, new ArrayList<>(List.of(11, 13)));
            final Readings original = new Readings(List.of(reading, reading));
            when(source.load()).thenReturn(original);

            assertSame(original, dao.getKryo("readings"));
            stamp.setNanos(1);
            reading.samples().clear();
            final Readings copy = assertInstanceOf(Readings.class, dao.getKryo("readings"));
            assertNotSame(original, copy);
            assertEquals((byte) -2, copy.code);
            assertEquals('\u03bb', copy.unit);
            assertEquals((short) 32000, copy.limit);
            assertEquals(9_000_000_000L, copy.version);
            assertEquals(3.25f, copy.scale);
            assertEquals(-0.125d, copy.offset);
            final var iterator = copy.iterator();
            final Reading copied = iterator.next();
            assertSame(copied, iterator.next());
            assertNotSame(reading, copied);
            assertEquals(Timestamp.valueOf("2024-05-06 07:08:09.123456789"), copied.timestamp());
            assertEquals(List.of(11, 13), copied.samples());

            copied.samples().removeFirst();
            final Readings next = (Readings) dao.getKryo("readings");
            assertEquals(List.of(11, 13), next.iterator().next().samples());
            verify(source).load();
        }

        @ParameterizedTest(name = "descendant loader = {0}")
        @ValueSource(booleans = { false, true })
        void kryo_customContainerFromAnotherLoader_keepsItsRuntimeClassAndCopiesItsContents(final boolean descendant) throws Exception {
            final ClassLoader parent = descendant ? DaoImpl.class.getClassLoader() : ClassLoader.getPlatformClassLoader();
            final Class<?> container = new ContainerLoader(parent).defineReadings();
            final var constructor = container.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            final var reading = new Reading(new Timestamp(1L), new ArrayList<>(List.of(7, 9)));
            final Object original = constructor.newInstance(List.of(reading));
            when(source.load()).thenReturn(original);

            assertSame(original, dao.getKryo("isolated"));
            reading.samples().removeFirst();
            final Object copy = dao.getKryo("isolated");

            assertNotSame(original, copy);
            assertSame(container, copy.getClass());
            final Reading copied = (Reading) ((Collection<?>) copy).iterator().next();
            assertEquals(List.of(7, 9), copied.samples());
            verify(source).load();
        }

        @Test
        void kryo_bidirectionalMap_buildsFreshViewsAndALiveInverseOnCacheHits() {
            final BiMap<String, Long> map = BiMap.of("first", 1L, "second", 2L);
            assertEquals(Set.of("first", "second"), map.keySet());
            assertEquals(Set.of(1L, 2L), map.values());
            assertEquals(2, map.entrySet().size());
            when(source.load()).thenReturn(map);

            assertSame(map, dao.getKryo("inverse"));
            map.clear();
            final BiMap<?, ?> forward = (BiMap<?, ?>) dao.getKryo("inverse");
            final BiMap<?, ?> inverse = forward.inverse();

            assertSame(forward, inverse.inverse());
            assertSame(inverse, forward.inverse());
            assertEquals(Set.of("first", "second"), forward.keySet());
            assertEquals(Set.of(1L, 2L), forward.values());
            assertEquals("second", inverse.remove(2L));
            assertEquals(Map.of("first", 1L), forward);
            final BiMap<?, ?> next = (BiMap<?, ?>) dao.getKryo("inverse");
            assertEquals(Map.of("first", 1L, "second", 2L), next);
            assertEquals("second", next.inverse().get(2L));
        }

        @ParameterizedTest(name = "inverse precedes forward map = {0}")
        @ValueSource(booleans = { false, true })
        void kryo_bidirectionalMap_copiesBothDirectionsAsOneLivePair(final boolean inverseFirst) {
            final BiMap<String, Long> map = BiMap.of("first", 1L, "second", 2L);
            final List<?> graph = inverseFirst ? ImmutableList.of(map.inverse(), map) : ImmutableList.of(map, map.inverse());
            when(source.load()).thenReturn(graph);

            assertSame(graph, dao.getKryo("pair"));
            map.clear();
            final List<?> copy = (List<?>) dao.getKryo("pair");
            final BiMap<?, ?> forward = (BiMap<?, ?>) copy.get(inverseFirst ? 1 : 0);
            final BiMap<?, ?> inverse = (BiMap<?, ?>) copy.get(inverseFirst ? 0 : 1);
            final Set<?> keys = forward.keySet();
            final Set<?> values = inverse.keySet();

            assertSame(forward, inverse.inverse());
            assertSame(inverse, forward.inverse());
            assertEquals("second", inverse.remove(2L));
            assertEquals(Map.of("first", 1L), forward);
            assertEquals(Set.of("first"), keys);
            assertEquals(1L, forward.remove("first"));
            assertEquals(Map.of(), inverse);
            assertTrue(values.isEmpty());

            final List<?> next = (List<?>) dao.getKryo("pair");
            assertEquals(Map.of("first", 1L, "second", 2L), next.get(inverseFirst ? 1 : 0));
            assertEquals(Map.of(1L, "first", 2L, "second"), next.get(inverseFirst ? 0 : 1));
            verify(source).load();
        }

        @Test
        @SuppressWarnings("unchecked")
        void kryo_entryLeadingBackToInverseKeepsBothBackingMapsLive() {
            final BiMap<String, Object> map = new BiMap<>();
            final Object[] slot = { map.inverse() };
            map.put("self", slot);
            when(source.load()).thenReturn(map);

            assertSame(map, dao.getKryo("cycle"));
            slot[0] = null;
            map.clear();
            for (int hit = 0; hit < 2; hit++) {
                final BiMap<String, Object> copy = (BiMap<String, Object>) dao.getKryo("cycle");
                final BiMap<Object, String> inverse = copy.inverse();
                final Object[] copiedSlot = (Object[]) copy.get("self");
                assertNotSame(slot, copiedSlot);
                assertSame(inverse, copiedSlot[0]);
                assertSame(copy, inverse.inverse());
                assertEquals("self", inverse.get(copiedSlot));
                inverse.put(1L, "added");
                assertEquals(1L, copy.get("added"));
                copy.put("another", 2L);
                assertEquals("another", inverse.get(2L));
                assertEquals("self", inverse.remove(copiedSlot));
                assertEquals(Map.of("added", 1L, "another", 2L), copy);
            }
            verify(source).load();
        }

        @Test
        @SuppressWarnings("unchecked")
        void kryo_identityMapCanContainItsOwnInverseDirectly() {
            final BiMap<Object, Object> map = new BiMap<>(IdentityHashMap::new, IdentityHashMap::new);
            map.put("self", map.inverse());
            when(source.load()).thenReturn(map);
            assertSame(map, dao.getKryo("identityCycle"));
            final BiMap<Object, Object> copy = (BiMap<Object, Object>) dao.getKryo("identityCycle");
            assertSame(copy.inverse(), copy.get("self"));
            copy.inverse().put(1L, "added");
            assertEquals(1L, copy.get("added"));
            assertEquals("self", copy.inverse().remove(copy.inverse()));
            assertEquals(1, copy.size());
            assertEquals(1, map.size());
            verify(source).load();
        }

        @Test
        void kryo_copiedViews_keepTheirBackingReferencesWithinEachSnapshot() {
            final List<String> list = new ArrayList<>(List.of("before", "middle", "after"));
            final Set<Object> set = Collections.newSetFromMap(new IdentityHashMap<>());
            final List<String> middle = list.subList(1, 2);
            final List<Object> graph = ImmutableList.of(list, middle, set);
            set.add(middle);
            when(source.load()).thenReturn(graph);

            assertSame(graph, dao.getKryo("views"));
            list.clear();
            set.clear();
            final List<?> copy = (List<?>) dao.getKryo("views");
            final List<?> slice = (List<?>) copy.get(1);
            final Set<?> members = (Set<?>) copy.get(2);
            assertTrue(members.contains(slice));
            assertFalse(members.contains(List.of("middle")));
            assertEquals(List.of("middle"), slice);
            slice.clear();
            assertEquals(List.of("before", "after"), copy.get(0));
            assertEquals(List.of("before", "middle", "after"), ((List<?>) dao.getKryo("views")).get(0));
            verify(source).load();
        }

        @Test
        void kryo_failingRecordConstructor_doesNotPoisonTheNextCopyOfTheSameRecord() {
            final var values = new ArrayList<>(List.of(1));
            final var reading = new Reading(new Timestamp(42L), values);
            when(source.load()).thenReturn(reading);
            values.clear();

            final com.esotericsoftware.kryo.KryoException failure = assertThrows(com.esotericsoftware.kryo.KryoException.class, () -> dao.getKryo("retry"));
            assertTrue(failure.getMessage().contains(Reading.class.getName()), failure::getMessage);
            assertInstanceOf(IllegalArgumentException.class, failure.getCause().getCause());
            values.add(2);
            assertSame(reading, dao.getKryo("retry"));
            values.add(3);
            assertEquals(List.of(2), ((Reading) dao.getKryo("retry")).samples());
            verify(source, times(2)).load();
        }

        @Test
        void json_cyclicContainer_rejectsTheCycleButAllowsSharedAcyclicChildrenOnRetry() {
            final List<Object> cyclic = new ArrayList<>();
            cyclic.add(cyclic);
            final EnumSet<SnapshotDay> shared = EnumSet.of(SnapshotDay.MONDAY);
            final List<Object> acyclic = List.of(shared, shared);
            when(source.load()).thenReturn(cyclic, acyclic);

            final ParsingException failure = assertThrows(ParsingException.class, () -> dao.getJson("retry"));
            assertTrue(failure.getMessage().contains("Cyclic containers"));
            assertSame(acyclic, dao.getJson("retry"));
            shared.clear();
            assertEquals(List.of(Set.of(SnapshotDay.MONDAY), Set.of(SnapshotDay.MONDAY)), dao.getJson("retry"));
            verify(source, times(2)).load();
        }

        @Test
        void json_sortedConcurrentMap_preservesComparatorAndNestedTimePrecision() {
            final var events = new ConcurrentSkipListMap<Integer, Calendar>(Comparator.reverseOrder());
            final Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone("Asia/Kathmandu"));
            calendar.setTimeInMillis(1_702_005_600_123L);
            events.put(1, calendar);
            events.put(2, (Calendar) calendar.clone());
            when(source.load()).thenReturn(events);

            assertSame(events, dao.getEvents("calendar"));
            calendar.clear();
            final var cached = dao.getEvents("calendar");
            assertNotSame(events, cached);
            assertEquals(List.of(2, 1), new ArrayList<>(cached.keySet()));
            assertEquals("Asia/Kathmandu", cached.get(1).getTimeZone().getID());
            assertEquals(1_702_005_600_123L, cached.get(1).getTimeInMillis());
            cached.get(1).clear();
            assertEquals(1_702_005_600_123L, dao.getEvents("calendar").get(1).getTimeInMillis());
            verify(source).load();
        }

        @Test
        void json_timestampMapKeysAndValues_keepNanosecondsAndImmutableShape() {
            final Instant instant = Instant.parse("2024-05-06T07:08:09.123456789Z");
            final Timestamp k = Timestamp.from(instant);
            final ImmutableMap<Timestamp, Instant> original = ImmutableMap.of(k, instant);
            when(source.load()).thenReturn(original);

            assertSame(original, dao.getJson("timestamp"));
            k.setNanos(999);
            final Map<?, ?> copy = assertInstanceOf(ImmutableMap.class, dao.getJson("timestamp"));
            assertEquals(instant, copy.get(Timestamp.from(instant)));
            assertNotSame(k, copy.keySet().iterator().next());
            assertThrows(UnsupportedOperationException.class, copy::clear);
            verify(source).load();
        }

        @Test
        void kryo_cycleThroughRecordConstructor_failsBeforePublishingAnIncompleteEntry() {
            final List<Object> children = new ArrayList<>();
            final SnapshotNode node = new SnapshotNode(children);
            children.add(node);
            when(source.load()).thenReturn(node);

            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getKryo("cycle"));
            assertTrue(failure.getMessage().contains("record constructor"));
            children.clear();
            assertSame(node, dao.getKryo("cycle"));
            assertNotSame(node, dao.getKryo("cycle"));
            verify(source, times(2)).load();
        }

        @Test
        void json_datesAtRootAsKeysAndInOptionals_keepMillisecondsAndAreIndependent() {
            final long millis = 1_701_002_003_456L;
            final Date date = new Date(millis);
            final Timestamp timestamp = Timestamp.from(Instant.parse("2023-05-14T08:22:46.123456789Z"));
            final Optional<Date> held = Optional.of(date);
            final Map<Date, String> keyed = Map.of(date, "entry");
            when(source.load()).thenReturn(date, timestamp, held, keyed);

            assertSame(date, dao.getJson("date"));
            assertSame(timestamp, dao.getJson("timestamp"));
            assertSame(held, dao.getJson("held"));
            assertSame(keyed, dao.getJson("map"));
            date.setTime(0);
            timestamp.setNanos(0);

            assertEquals(new Date(millis), dao.getJson("date"));
            assertEquals(Timestamp.from(Instant.parse("2023-05-14T08:22:46.123456789Z")), dao.getJson("timestamp"));
            assertEquals(Optional.of(new Date(millis)), dao.getJson("held"));
            assertEquals(Map.of(new Date(millis), "entry"), dao.getJson("map"));
            verify(source, times(4)).load();
        }

        @ParameterizedTest
        @MethodSource("immutableValues")
        void json_immutableResultsAndTheirOptionalWrappersAreSafeToReuse(final Object value) {
            when(source.load()).thenReturn(value);
            assertSame(value, dao.getJson("immutable"));
            assertSame(value, dao.getJson("immutable"));
            verify(source).load();
        }

        static Stream<Object> immutableValues() {
            return Stream.of(Optional.of("value"), u.Optional.of(SnapshotDay.MONDAY), u.Nullable.of(42), Optional.empty(), u.Optional.empty(),
                    u.Nullable.of(null), Boolean.TRUE, (byte) 42, (short) 42, 42L, 4.25f, 4.25d, 'x', java.math.BigInteger.TEN, new BigDecimal("10.00"),
                    new UUID(1, 2));
        }

        @Test
        void json_mapWithAFixedKeyTypeFallsBackToTheRuntimeValueType() {
            final NamedSnapshotRow row = new NamedSnapshotRow();
            row.id = 27L;
            row.setName("Ada");
            final StringMap<NamedSnapshotRow> values = new StringMap<>();
            values.put("first", row);
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getRowsByName("names"));
            row.setName("changed");
            values.clear();

            final StringMap<NamedSnapshotRow> copy = dao.getRowsByName("names");
            assertNotSame(values, copy);
            final NamedSnapshotRow saved = copy.get("first");
            assertNotSame(row, saved);
            assertEquals(27L, saved.id);
            assertEquals("Ada", saved.getName());
            saved.setName("changed again");
            assertEquals("Ada", dao.getRowsByName("names").get("first").getName());
            verify(source).load();
        }

        @Test
        void json_unavailableRuntimeMapTypeFallsBackToTheDeclaredValueType() {
            final Map<String, Long> counts = new LinkedHashMap<>(Map.of("total", 4L));
            final List<Map<String, Long>> input = List.of(counts);
            when(source.load()).thenReturn(input);
            final AtomicBoolean attempted = new AtomicBoolean();
            try (var types = Mockito.mockStatic(com.landawn.abacus.type.Type.class, invocation -> {
                if ("of".equals(invocation.getMethod().getName()) && invocation.getArguments().length == 1
                        && invocation.getArgument(0) instanceof ParameterizedType type && type.getRawType() == LinkedHashMap.class) {
                    attempted.set(true);
                    throw new IllegalArgumentException("runtime map type unavailable");
                }
                return invocation.callRealMethod();
            })) {
                assertSame(input, dao.getCounts("totals"));
                counts.put("total", 9L);

                final Map<String, Long> copy = dao.getCounts("totals").getFirst();
                assertTrue(attempted.get());
                assertNotSame(counts, copy);
                assertEquals(Map.of("total", 4L), copy);
                verify(source).load();
            }
        }

        @Test
        void json_declaredMapRestoresLongKeysEvenWhenTheyFitInAnInteger() {
            final Map<Long, String> values = new LinkedHashMap<>(Map.of(1L, "one"));
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getLabels("labels"));
            values.clear();
            final Map<Long, String> copy = dao.getLabels("labels");
            assertEquals(Map.of(1L, "one"), copy);
            copy.clear();
            assertEquals("one", dao.getLabels("labels").get(1L));
            verify(source).load();
        }

        @Test
        void json_sortedMapDistinguishesNullFromTheStringNullAndCopiesOptionalTimestamps() {
            final TreeMap<String, Optional<Timestamp>> values = new TreeMap<>(Comparator.nullsFirst(Comparator.reverseOrder()));
            final Timestamp time = snapshotTimestamp();
            values.put(null, Optional.of(time));
            values.put("null", Optional.empty());
            values.put("a", Optional.of(new Timestamp(5)));
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getTimes("nullable"));
            time.setTime(0);
            values.clear();

            final Map<String, Optional<Timestamp>> copy = dao.getTimes("nullable");
            assertInstanceOf(TreeMap.class, copy);
            assertEquals(java.util.Arrays.asList(null, "null", "a"), new ArrayList<>(copy.keySet()));
            assertEquals(Optional.of(snapshotTimestamp()), copy.get(null));
            assertEquals(Optional.empty(), copy.get("null"));
            assertEquals(Optional.of(new Timestamp(5)), copy.get("a"));

            copy.get(null).orElseThrow().setTime(0);
            assertEquals(Optional.of(snapshotTimestamp()), dao.getTimes("nullable").get(null));
            verify(source).load();
        }

        @Test
        void json_untypedChildrenKeepTheirOrderAndWrappedEnums() {
            final ConcurrentSkipListSet<Timestamp> times = new ConcurrentSkipListSet<>(Comparator.reverseOrder());
            times.addAll(descendingTimes());
            final var map = new ConcurrentSkipListMap<Integer, Timestamp>(Comparator.reverseOrder());
            map.putAll(descendingMap());
            final Object[] values = { times, map, Optional.of(SnapshotDay.MONDAY), u.Nullable.of(null) };
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getJson("nested"));
            times.clear();
            map.clear();
            final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("nested"));
            final Set<?> sortedTimes = assertInstanceOf(ConcurrentSkipListSet.class, copy[0]);
            final Map<?, ?> sortedMap = assertInstanceOf(ConcurrentSkipListMap.class, copy[1]);
            assertSame(Comparator.reverseOrder(), ((ConcurrentSkipListSet<?>) sortedTimes).comparator());
            assertSame(Comparator.reverseOrder(), ((ConcurrentSkipListMap<?, ?>) sortedMap).comparator());
            assertEquals(List.of(snapshotTimestamp(), new Timestamp(1)), new ArrayList<>(sortedTimes));
            assertEquals(List.of(2, 1), new ArrayList<>(sortedMap.keySet()));
            assertEquals(snapshotTimestamp(), sortedMap.get(2));
            assertEquals(Optional.of(SnapshotDay.MONDAY), copy[2]);
            assertEquals(u.Nullable.of(null), copy[3]);
            verify(source).load();
        }

        @Test
        void json_untypedMapsInferKeysAndValuesIndependently() {
            final Map<Object, String> mixedKeys = new LinkedHashMap<>();
            mixedKeys.put("first", "one");
            mixedKeys.put(2, "two");
            final Map<String, Object> mixedValues = new LinkedHashMap<>();
            mixedValues.put("first", "one");
            mixedValues.put("second", 2);
            final Map<Object, Object> mixedBoth = new LinkedHashMap<>();
            mixedBoth.put("first", "one");
            mixedBoth.put(2, 2);
            when(source.load()).thenReturn(mixedKeys, mixedValues, mixedBoth);

            assertSame(mixedKeys, dao.getJson("keys"));
            assertSame(mixedValues, dao.getJson("values"));
            assertSame(mixedBoth, dao.getJson("both"));
            mixedKeys.clear();
            mixedValues.clear();
            mixedBoth.clear();

            final Map<?, ?> keys = assertInstanceOf(Map.class, dao.getJson("keys"));
            assertEquals(List.of("one", "two"), new ArrayList<>(keys.values()));
            assertEquals(Map.of("first", "one", "second", 2), dao.getJson("values"));
            final Map<?, ?> both = assertInstanceOf(Map.class, dao.getJson("both"));
            assertEquals(List.of("one", 2), new ArrayList<>(both.values()));
            verify(source, times(3)).load();
        }

        @Test
        void json_rootEnumSetClonesAreIndependentOnBothStoreAndRead() {
            final EnumSet<SnapshotDay> original = EnumSet.of(SnapshotDay.MONDAY);
            when(source.load()).thenReturn(original);
            assertSame(original, dao.getJson("week"));
            original.clear();

            final EnumSet<?> copy = assertInstanceOf(EnumSet.class, dao.getJson("week"));
            assertEquals(Set.of(SnapshotDay.MONDAY), copy);
            copy.clear();
            assertEquals(Set.of(SnapshotDay.MONDAY), dao.getJson("week"));
            verify(source).load();
        }

        @Test
        void json_unconstructibleOptionalValueDoesNotPoisonTheCacheKey() {
            final var invalid = Optional.of(new RequiredValues("first", "second"));
            final var recovered = Optional.of(new ArrayList<>(List.of("recovered")));
            when(source.load()).thenReturn(invalid, recovered);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.getJson("retry optional"));
            assertTrue(failure.getMessage().contains("RequiredValues"), failure::getMessage);
            assertTrue(failure.getMessage().contains("No default constructor"), failure::getMessage);

            assertSame(recovered, dao.getJson("retry optional"));
            recovered.orElseThrow().clear();
            assertEquals(Optional.of(List.of("recovered")), dao.getJson("retry optional"));
            verify(source, times(2)).load();
        }

        @Test
        void json_untypedOptionalAndAnonymousElementsUseConstructibleLists() {
            final var items = new ArrayList<>(List.of("one", "two"));
            final var held = Optional.of(items);
            final List<String> anonymous = new ArrayList<>(items) {
                private static final long serialVersionUID = 1L;
            };
            final var nested = List.of(anonymous);
            when(source.load()).thenReturn(held, nested);

            assertSame(held, dao.getJson("held list"));
            assertSame(nested, dao.getJson("anonymous"));
            items.clear();
            anonymous.clear();

            assertEquals(Optional.of(List.of("one", "two")), dao.getJson("held list"));
            assertEquals(List.of(List.of("one", "two")), dao.getJson("anonymous"));
            verify(source, times(2)).load();
        }

        @Test
        void json_nonListImmutableSliceRetainsElementOrderAndImmutability() {
            final var slice = N.slice(new ArrayDeque<>(List.of("first", "second", "last")), 0, 2);
            when(source.load()).thenReturn(slice);
            assertSame(slice, dao.getJson("slice"));
            final ImmutableList<?> copy = assertInstanceOf(ImmutableList.class, dao.getJson("slice"));
            assertEquals(List.of("first", "second"), copy);
            verify(source).load();
        }

        @Test
        void json_untypedArrayUsesTheParsersMapRepresentationForNestedBeans() {
            final SnapshotRow row = new SnapshotRow();
            row.id = 37L;
            final Object[] original = { null, List.of(row) };
            when(source.load()).thenReturn(original);
            assertSame(original, dao.getJson("rows"));
            row.id = 99L;

            final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("rows"));
            assertNull(copy[0]);
            final List<?> rows = assertInstanceOf(List.class, copy[1]);
            final Map<?, ?> value = assertInstanceOf(Map.class, rows.getFirst());
            assertEquals(37L, assertInstanceOf(Number.class, value.get("id")).longValue());
            verify(source).load();
        }

        @Test
        void json_genericArrayPreservesBeanSubtypesInsideTheBoundList() {
            final NamedSnapshotRow row = new NamedSnapshotRow();
            row.id = 37L;
            row.setName("saved");
            final var groups = Collections.singletonList(new List<?>[] { List.of(row) });
            when(source.load()).thenReturn(groups);

            assertSame(groups, dao.getGroups("typed"));
            row.id = 99L;
            row.setName("changed");

            final SnapshotRow copy = dao.getGroups("typed").getFirst()[0].getFirst();
            assertEquals(37L, copy.id);
            assertEquals("saved", assertInstanceOf(NamedSnapshotRow.class, copy).getName());
            verify(source).load();
        }

        @Test
        void json_untypedArrayCopiesNestedContainersAndRetainsEnumMapKeyType() {
            final Timestamp stamp = Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
            final EnumMap<SnapshotDay, Timestamp> days = new EnumMap<>(SnapshotDay.class);
            days.put(SnapshotDay.MONDAY, stamp);
            final Object[] tree = { days, new Object[] { stamp, "text" }, List.of(stamp), Map.of("at", stamp), null };
            when(source.load()).thenReturn(tree);

            assertSame(tree, dao.getJson("tree"));
            days.clear();
            stamp.setNanos(0);

            final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("tree"));
            final Timestamp expected = Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
            assertNotSame(tree, copy);
            assertEquals(Map.of(SnapshotDay.MONDAY, expected), assertInstanceOf(EnumMap.class, copy[0]));
            assertEquals(List.of(expected, "text"), copy[1]);
            assertEquals(List.of(expected), copy[2]);
            assertEquals(Map.of("at", expected), copy[3]);
            assertEquals(5, copy.length);
            assertNull(copy[4]);
            verify(source).load();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("timestampCollections")
        void json_collectionCopiesRetainTheirTypeOrderAndPrecision(final Class<?> type, final Collection<Timestamp> values) {
            final Timestamp original = values.iterator().next();
            final Timestamp expected = (Timestamp) original.clone();
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getJson("collection"));
            original.setNanos(0);

            final Collection<?> copy = (Collection<?>) assertInstanceOf(type, dao.getJson("collection"));
            assertNotSame(values, copy);
            assertEquals(expected, copy.iterator().next());
            assertEquals(values.size(), copy.size());
            if (copy instanceof ImmutableCollection<?>) {
                assertThrows(UnsupportedOperationException.class, copy::clear);
            }
            verify(source).load();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("timestampMaps")
        void json_mapCopiesRetainTheirTypeOrderingAndIndependentValues(final Class<?> type, final Map<Integer, Timestamp> values) {
            final Timestamp expected = (Timestamp) values.get(2).clone();
            when(source.load()).thenReturn(values);

            assertSame(values, dao.getJson("map"));
            values.get(2).setNanos(0);

            final Map<?, ?> copy = (Map<?, ?>) assertInstanceOf(type, dao.getJson("map"));
            assertNotSame(values, copy);
            assertEquals(expected, copy.get(2));
            assertEquals(new ArrayList<>(values.keySet()), new ArrayList<>(copy.keySet()));
            if (copy instanceof ImmutableMap<?, ?>) {
                assertThrows(UnsupportedOperationException.class, copy::clear);
            }
            verify(source).load();
        }

        @Test
        void json_incompatibleSortedContainerRejectsOrderChangesAndAllowsRetry() {
            final CustomSet<Timestamp> descending = new CustomSet<>(Comparator.reverseOrder());
            descending.add(new Timestamp(1));
            descending.add(new Timestamp(2));
            final CustomSet<Timestamp> ascending = new CustomSet<>();
            ascending.addAll(descending);
            when(source.load()).thenReturn(descending, ascending);

            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("sorted"));
            assertTrue(failure.getMessage().contains("changed the order"), failure::getMessage);
            assertSame(ascending, dao.getJson("sorted"));
            assertEquals(ascending, dao.getJson("sorted"));
            verify(source, times(2)).load();
        }

        @Test
        void cacheResult_singleUseValuesRemainWithCallerEvenWhenWrapped() throws Exception {
            try (StringReader reader = new StringReader("one")) {
                final var iterator = List.of("item").iterator();
                final var held = Optional.of(reader);
                when(source.load()).thenReturn(held, iterator, "ordinary");

                assertSame(held, dao.getJson("one-shot"));
                assertEquals('o', reader.read());
                assertSame(iterator, dao.getJson("one-shot"));
                assertEquals("item", iterator.next());
                assertEquals("ordinary", dao.getJson("one-shot"));
                assertEquals("ordinary", dao.getJson("one-shot"));
                verify(source, times(3)).load();
            }
        }

        @Test
        void cacheResult_datasetSizeUsesRowsAndKeepsTypedValuesOnHit() {
            final Dataset small = new RowDataset(List.of("id", "name"), List.of(List.of(1L), List.of("one")));
            final Dataset accepted = new RowDataset(List.of("id"), List.of(List.of(1L, 2L)));
            when(source.load()).thenReturn(small, accepted);

            assertSame(small, dao.getPage("rows"));
            assertSame(accepted, dao.getPage("rows"));
            final Dataset copy = dao.getPage("rows");
            assertNotSame(accepted, copy);
            assertEquals(List.of(1L, 2L), copy.getColumn(0));
            verify(source, times(2)).load();
        }

        @Test
        void json_nestedImmutableMapsAndSetsKeepTheirSortedImplementations() {
            final List<ImmutableSet<Timestamp>> sets = List.of(ImmutableNavigableSet.wrap(descendingTimes()));
            final List<ImmutableMap<Integer, Timestamp>> maps = List.of(ImmutableSortedMap.wrap(descendingMap()));
            when(source.load()).thenReturn(sets, maps);

            assertSame(sets, dao.getSets("times"));
            assertSame(maps, dao.getMaps("values"));
            final var cachedTimes = dao.getSets("times").getFirst();
            final var cachedValues = dao.getMaps("values").getFirst();
            assertInstanceOf(ImmutableNavigableSet.class, cachedTimes);
            assertInstanceOf(ImmutableSortedMap.class, cachedValues);
            assertEquals(List.of(snapshotTimestamp(), new Timestamp(1)), new ArrayList<>(cachedTimes));
            assertEquals(List.of(2, 1), new ArrayList<>(cachedValues.keySet()));
            assertNotSame(sets.getFirst().iterator().next(), cachedTimes.iterator().next());
            assertNotSame(maps.getFirst().get(2), cachedValues.get(2));
            verify(source, times(2)).load();
        }

        @Test
        void json_sortedCopyRejectsKeysCollapsedByNaturalOrdering() {
            final CustomSet<BigDecimal> sourceValues = new CustomSet<>(Comparator.comparingInt(BigDecimal::scale));
            sourceValues.add(new BigDecimal("2.0"));
            sourceValues.add(new BigDecimal("2.00"));
            when(source.load()).thenReturn(sourceValues, "retry");

            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("scale"));
            assertTrue(failure.getMessage().contains("changed the size"), failure::getMessage);
            assertEquals("retry", dao.getJson("scale"));
            verify(source, times(2)).load();
        }

        @Test
        void json_sortedCopyRetainsComparisonFailureAndDoesNotCacheTheEntry() {
            final IllegalArgumentException cause = new IllegalArgumentException("unknown timestamp");
            final CustomSet<Timestamp> times = new CustomSet<>((left, right) -> {
                if (left != right) {
                    throw cause;
                }
                return 0;
            });
            times.add(snapshotTimestamp());
            when(source.load()).thenReturn(times, "retry");

            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("compare"));
            assertSame(cause, failure.getCause());
            assertEquals("retry", dao.getJson("compare"));
            verify(source, times(2)).load();
        }

        @Test
        void serializeCacheKey_covariantArgumentArrays_haveStableValueSensitiveKeys() {
            final String k = DaoImpl.serializeCacheKey(new String[] { "one", "two" });
            assertNotNull(k);
            assertEquals(k, DaoImpl.serializeCacheKey(new String[] { "one", "two" }));
            assertFalse(k.equals(DaoImpl.serializeCacheKey(new String[] { "two", "one" })));
        }

        private static Timestamp snapshotTimestamp() {
            return Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
        }

        private static TreeSet<Timestamp> descendingTimes() {
            final TreeSet<Timestamp> sorted = new TreeSet<>(Comparator.reverseOrder());
            sorted.add(snapshotTimestamp());
            sorted.add(new Timestamp(1));
            return sorted;
        }

        private static TreeMap<Integer, Timestamp> descendingMap() {
            final TreeMap<Integer, Timestamp> sorted = new TreeMap<>(Comparator.reverseOrder());
            sorted.put(1, new Timestamp(1));
            sorted.put(2, snapshotTimestamp());
            return sorted;
        }

        static Stream<Arguments> timestampCollections() {
            final CustomSet<Timestamp> custom = new CustomSet<>();
            custom.add(snapshotTimestamp());
            return Stream.of(Arguments.of(ImmutableList.class, ImmutableList.of(snapshotTimestamp())),
                    Arguments.of(ImmutableSet.class, ImmutableSet.of(snapshotTimestamp())),
                    Arguments.of(ImmutableCollection.class, ImmutableCollection.wrap(List.of(snapshotTimestamp()))),
                    Arguments.of(LinkedHashSet.class, Collections.unmodifiableSet(new LinkedHashSet<>(descendingTimes()))),
                    Arguments.of(TreeSet.class, Collections.unmodifiableSortedSet(descendingTimes())),
                    Arguments.of(ImmutableSortedSet.class, ImmutableSortedSet.wrap(descendingTimes())),
                    Arguments.of(ImmutableNavigableSet.class, ImmutableNavigableSet.wrap(descendingTimes())),
                    Arguments.of(ConcurrentSkipListSet.class, new ConcurrentSkipListSet<>(descendingTimes())), Arguments.of(CustomSet.class, custom));
        }

        static Stream<Arguments> timestampMaps() {
            final CustomMap<Integer, Timestamp> custom = new CustomMap<>();
            custom.putAll(descendingMap());
            return Stream.of(Arguments.of(ImmutableBiMap.class, ImmutableBiMap.of(2, snapshotTimestamp())),
                    Arguments.of(LinkedHashMap.class, Collections.unmodifiableMap(new LinkedHashMap<>(descendingMap()))),
                    Arguments.of(TreeMap.class, Collections.unmodifiableSortedMap(descendingMap())),
                    Arguments.of(ImmutableSortedMap.class, ImmutableSortedMap.wrap(descendingMap())),
                    Arguments.of(ImmutableNavigableMap.class, ImmutableNavigableMap.wrap(descendingMap())), Arguments.of(CustomMap.class, custom));
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class JsonCacheKeyAndShapeBranches {

        public enum TwoConstantSubclassesEnum {
            ONE {
                @SuppressWarnings("unused")
                int code() {
                    return 1;
                }
            },
            TWO {
                @SuppressWarnings("unused")
                int code() {
                    return 2;
                }
            }
        }

        public enum SubclassJsonXmlValueEnum {
            FIRST {
                @com.landawn.abacus.annotation.JsonXmlValue
                public String encoded() {
                    return "f";
                }
            },
            SECOND
        }

        public enum JacksonJsonValueEnum {
            A, B;

            @com.fasterxml.jackson.annotation.JsonValue
            public String wire() {
                return name().toLowerCase();
            }
        }

        public enum DeprecatedOnlyEnum {
            @Deprecated
            ONLY;

            @Deprecated
            public int tag() {
                return 1;
            }
        }

        @JsonXmlConfig
        public enum ConfiguredEnum {
            X, Y
        }

        public static class SafeEnumHolderBean {
            private TwoConstantSubclassesEnum sub;
            private DeprecatedOnlyEnum dep;
            @JsonXmlField(name = "label_alias")
            private String label;

            public SafeEnumHolderBean(final TwoConstantSubclassesEnum sub, final DeprecatedOnlyEnum dep, final String label) {
                this.sub = sub;
                this.dep = dep;
                this.label = label;
            }

            public TwoConstantSubclassesEnum getSub() {
                return sub;
            }

            public void setSub(final TwoConstantSubclassesEnum sub) {
                this.sub = sub;
            }

            public DeprecatedOnlyEnum getDep() {
                return dep;
            }

            public void setDep(final DeprecatedOnlyEnum dep) {
                this.dep = dep;
            }

            public String getLabel() {
                return label;
            }

            public void setLabel(final String label) {
                this.label = label;
            }
        }

        public static class UnsafeSubclassJsonValueBean {
            private SubclassJsonXmlValueEnum val;

            public UnsafeSubclassJsonValueBean(final SubclassJsonXmlValueEnum val) {
                this.val = val;
            }

            public SubclassJsonXmlValueEnum getVal() {
                return val;
            }

            public void setVal(final SubclassJsonXmlValueEnum val) {
                this.val = val;
            }
        }

        public static class UnsafeJacksonJsonValueBean {
            private JacksonJsonValueEnum val;

            public UnsafeJacksonJsonValueBean(final JacksonJsonValueEnum val) {
                this.val = val;
            }

            public JacksonJsonValueEnum getVal() {
                return val;
            }

            public void setVal(final JacksonJsonValueEnum val) {
                this.val = val;
            }
        }

        public static class UnsafeConfiguredEnumBean {
            private ConfiguredEnum val;

            public UnsafeConfiguredEnumBean(final ConfiguredEnum val) {
                this.val = val;
            }

            public ConfiguredEnum getVal() {
                return val;
            }

            public void setVal(final ConfiguredEnum val) {
                this.val = val;
            }
        }

        public static class TransientFieldBean {
            private String name;
            private transient int secret;

            public TransientFieldBean(final String name, final int secret) {
                this.name = name;
                this.secret = secret;
            }

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }

            public int getSecret() {
                return secret;
            }

            public void setSecret(final int secret) {
                this.secret = secret;
            }
        }

        public static class LossyTypeFieldBean {
            @JsonXmlField(type = "String")
            private int code;

            public LossyTypeFieldBean(final int code) {
                this.code = code;
            }

            public int getCode() {
                return code;
            }

            public void setCode(final int code) {
                this.code = code;
            }
        }

        public static class LossyNumberFormatBean {
            @JsonXmlField(numberFormat = "0.00")
            private double amount;

            public LossyNumberFormatBean(final double amount) {
                this.amount = amount;
            }

            public double getAmount() {
                return amount;
            }

            public void setAmount(final double amount) {
                this.amount = amount;
            }
        }

        public static class LossyDateFormatBean {
            @JsonXmlField(dateFormat = "yyyy-MM-dd")
            private String text;

            public LossyDateFormatBean(final String text) {
                this.text = text;
            }

            public String getText() {
                return text;
            }

            public void setText(final String text) {
                this.text = text;
            }
        }

        public static class CustomNonBuiltInCondition extends com.landawn.abacus.query.condition.AbstractCondition {
            public CustomNonBuiltInCondition() {
                super(com.landawn.abacus.query.condition.Operator.EMPTY);
            }

            @Override
            public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                return ImmutableList.empty();
            }

            @Override
            public String toSql(final com.landawn.abacus.util.NamingPolicy namingPolicy) {
                return "1=1";
            }
        }

        public interface SelfIterable extends Iterable<SelfIterable> {
        }

        public static class ShapeEntity {
            @Id
            public long id;
            public String name;
        }

        @CacheResult(enabled = true, filter = { "get_by" })
        public interface UnderscoreFilterAndShapeDao extends ReadOnlyCrudDao<ShapeEntity, Long, UnderscoreFilterAndShapeDao> {
            @Query("SELECT id FROM shape_entity WHERE id = ?")
            Object get_by_id(int id) throws SQLException;

            @CacheResult(enabled = true)
            @Query("SELECT id, name FROM shape_entity WHERE id = ?")
            List<Map<String, Object>> getRow(int id) throws SQLException;

            @CacheResult(enabled = true)
            default com.landawn.abacus.util.Tuple<?> rawTuple() {
                return com.landawn.abacus.util.Tuple.of("a");
            }

            @CacheResult(enabled = true)
            default SelfIterable selfIterable() {
                return null;
            }

            @CacheResult(enabled = true)
            default List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<List<String>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>> deepNested() {
                return List.of();
            }
        }

        @Test
        void jsonCacheKeyArguments_coversEmptyArgsBeanEnumsLossyFieldsAndConditions() {
            final CustomNonBuiltInCondition customCond = new CustomNonBuiltInCondition();
            assertNotNull(DaoImpl.cacheKeyArguments(new Object[] { customCond }));
            assertNotNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.expr("1 = 1") }));
            assertNotNull(DaoImpl.cacheKeyArguments(
                    new Object[] { new com.landawn.abacus.query.condition.Binary("x", com.landawn.abacus.query.condition.Operator.IN, List.of(1, 2)) }));

            try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
                parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);

                // Empty args in JSON mode (L867)
                final Object[] empty = new Object[0];
                assertSame(empty, DaoImpl.cacheKeyArguments(empty));

                // Safe bean with two enum constant subclasses, unrelated annotations, benign @JsonXmlField (L943, 975, 978, 1008, 1018)
                final Object[] safeBean = DaoImpl
                        .cacheKeyArguments(new Object[] { new SafeEnumHolderBean(TwoConstantSubclassesEnum.TWO, DeprecatedOnlyEnum.ONLY, "ok") });
                assertNotNull(safeBean);

                // Unsafe enum / bean variants (L943, 957, 978, 1008, 1018)
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new UnsafeSubclassJsonValueBean(SubclassJsonXmlValueEnum.FIRST) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new UnsafeJacksonJsonValueBean(JacksonJsonValueEnum.A) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new UnsafeConfiguredEnumBean(ConfiguredEnum.X) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new TransientFieldBean("a", 1) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new LossyTypeFieldBean(1) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new LossyNumberFormatBean(1.5) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { new LossyDateFormatBean("2025-01-01") }));

                // Container operands inside Condition (L1075)
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.eq("x", List.of(1, 2)) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.eq("x", Map.of("k", 1)) }));
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.eq("x", com.landawn.abacus.util.EntityId.of("id", 1L)) }));

                // Scalar inside Condition vs top-level (L1134)
                assertNotNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.eq("x", 42), 42 }));

                // Custom non-built-in condition in JSON mode -> null (L1173)
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { customCond }));

                // Binary membership with Collection vs non-Collection (L1178)
                assertNotNull(DaoImpl.cacheKeyArguments(
                        new Object[] { new com.landawn.abacus.query.condition.Binary("x", com.landawn.abacus.query.condition.Operator.IN, List.of(1, 2)) }));
                assertNotNull(DaoImpl.cacheKeyArguments(new Object[] {
                        new com.landawn.abacus.query.condition.Binary("x", com.landawn.abacus.query.condition.Operator.IN, Filters.expr("1")) }));

                // Deeply nested IN exceeding MAX_NESTING (L1162)
                com.landawn.abacus.query.condition.Condition deep = new com.landawn.abacus.query.condition.Binary("x",
                        com.landawn.abacus.query.condition.Operator.IN, List.of(1));
                for (int i = 0; i < 18; i++) {
                    deep = Filters.not(deep);
                }
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { deep }));

                // Exhaust remaining budget right before collectInOperands (L1162)
                final List<Integer> bulk = Collections.nCopies(65_535, 1);
                assertNull(DaoImpl.cacheKeyArguments(
                        new Object[] { bulk, new com.landawn.abacus.query.condition.Binary("x", com.landawn.abacus.query.condition.Operator.IN, List.of(1)) }));

                // Row-value-constructor IN with invalid element (L1202)
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.in(List.of("a", "b"), List.of(List.of(1, Double.NaN))) }));

                // SqlExpression in JSON mode (L1215)
                assertNotNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.expr("1 = 1") }));
                // Built-in non-SqlExpression leaf condition (L1215)
                assertNull(DaoImpl.cacheKeyArguments(new Object[] { Filters.namedProperty("a") }));
            }
        }

        @Test
        void opaqueColumnsNonListRowContainerShapeAndRecursiveCachedRowTypes() throws SQLException {
            final List<Object> columnValues = List.of(List.of("a"), Map.of("k", "v"), new Object[] { "x" }, new RowDataset(List.of("c"), List.of(List.of("v"))),
                    com.landawn.abacus.util.Holder.of("h"), "plain");
            final AtomicInteger calls = new AtomicInteger();

            final DataSource ds = mock(DataSource.class);
            final Connection conn = mock(Connection.class);
            final java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
            final java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            final java.sql.ResultSetMetaData meta = mock(java.sql.ResultSetMetaData.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(ps);
            when(ps.getConnection()).thenReturn(conn);
            when(ps.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(1);
            when(meta.getColumnLabel(1)).thenReturn("id");
            when(meta.getColumnName(1)).thenReturn("id");
            when(meta.getColumnType(1)).thenReturn(java.sql.Types.JAVA_OBJECT);
            when(rs.next()).thenReturn(true);
            when(rs.getObject(1)).thenAnswer(inv -> {
                final int idx = calls.getAndIncrement();
                return columnValues.get(Math.min(idx / 2, columnValues.size() - 1));
            });

            final UnderscoreFilterAndShapeDao dao = JdbcUtil.createDao(UnderscoreFilterAndShapeDao.class, ds);

            // Opaque columns bypass caching (each of the 5 opaque types executes twice), while plain String caches (1 execution)
            for (int i = 0; i < 5; i++) {
                final int key = i + 1;
                final int before = calls.get();
                assertNotNull(dao.get_by_id(key));
                assertNotNull(dao.get_by_id(key));
                assertEquals(before + 2, calls.get());
            }
            final int beforePlain = calls.get();
            assertEquals("plain", dao.get_by_id(99));
            assertEquals("plain", dao.get_by_id(99));
            assertEquals(beforePlain + 1, calls.get());

            // Recursive / deeply nested cached row types work cleanly
            assertEquals(com.landawn.abacus.util.Tuple.of("a"), dao.rawTuple());
            assertNull(dao.selfIterable());
            assertEquals(List.of(), dao.deepNested());
        }
    }
}
