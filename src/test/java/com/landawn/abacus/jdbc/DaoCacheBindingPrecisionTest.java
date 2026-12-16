package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.KryoSerializable;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.parser.KryoParser;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.util.EnumType;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.matcher.ElementMatchers;

@Tag("2025")
class DaoCacheBindingPrecisionTest {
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

    public record DateFormattedKey(@JsonXmlField(dateFormat = "yyyy") java.util.Date value) {
    }

    public record ExplicitTypeKey(@JsonXmlField(type = "String") String value) {
    }

    @JsonXmlConfig(numberFormat = "0")
    public record RoundedKey(double value) {
    }

    @JsonXmlConfig(dateFormat = "yyyy")
    public record YearKey(java.util.Date value) {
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

    // The same outer class is loaded by the no-Kryo compatibility test in a separate JVM.
    @org.junit.jupiter.api.Nested
    class KryoKeys {
        private static final class RegisteredInput extends java.io.InputStream {
            @Override
            public int read() {
                throw new AssertionError("The cache key must not read the input");
            }
        }

        @Test
        void registeredInputsInMapsBypassCachingWithoutBeingRead() {
            final var parser = com.landawn.abacus.parser.ParserFactory.createKryoParser();
            parser.register(RegisteredInput.class, 2_000_031);
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { Map.of("data", new RegisteredInput()) }));
        }

        @Test
        void anOpaqueRegistrationTableSkipsGraphKeysButKeepsTimestampPrecision() {
            // Simulate a resolver whose registrations cannot be enumerated. Its ordinary Kryo operations still work.
            final var resolver = Mockito.mock(com.esotericsoftware.kryo.ClassResolver.class,
                    AdditionalAnswers.delegatesTo(new com.esotericsoftware.kryo.util.DefaultClassResolver()));
            final KryoParser parser = parserFor(new Kryo(resolver, null));

            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(1) }));
            final String first = DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000001") });
            assertNotNull(first);
            assertNotEquals(first, DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000002") }));
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { Map.of("id", new TransientCode(2)) }));
        }

        @ParameterizedTest
        @ValueSource(strings = { "1969-12-31 23:59:59.999999999", "2024-02-29 10:12:13.000000001" })
        void timestampAdapter_roundTripsTheFullFractionAcrossTheEpoch(final String dateTime) {
            final Kryo kryo = new Kryo();
            final Timestamp value = Timestamp.valueOf(dateTime);
            assertNotNull(DaoImpl.serializeCacheKey(parserFor(kryo), new Object[] { value }));

            try (Output output = new Output(32)) {
                kryo.writeObject(output, value);
                try (Input input = new Input(output.toBytes())) {
                    final Timestamp copy = kryo.readObject(input, Timestamp.class);
                    assertEquals(value, copy);
                    assertEquals(value.getNanos(), copy.getNanos());
                    assertNotSame(value, copy);
                }
            }
        }

        @Test
        void keyAdapters_refuseToDeserializeKeysAndTheirWriteOnlyComponents() {
            final Kryo kryo = new Kryo();
            final KryoParser parser = parserFor(kryo);
            assertNotNull(DaoImpl.serializeCacheKey(parser, new Object[] { "key" }));
            final ArgumentCaptor<KryoSerializable> key = ArgumentCaptor.forClass(KryoSerializable.class);
            Mockito.verify(parser).serialize(key.capture());

            try (Input input = new Input(new byte[0])) {
                assertThrows(UnsupportedOperationException.class, () -> key.getValue().read(kryo, input));
                assertThrows(UnsupportedOperationException.class, () -> kryo.readObject(input, DaoUtil.TypedParameter.class));
                assertThrows(UnsupportedOperationException.class, () -> kryo.readObject(input, RegisteredInput.class));
                assertEquals(0, input.position());
            }
        }

        @Test
        void keyAdapters_preserveCustomBindingAndNullAwareDateSerializers() {
            final Kryo kryo = new Kryo();
            final DateSerializer dates = new DateSerializer();
            dates.setAcceptsNull(true);
            final var bindings = Mockito.mock(com.esotericsoftware.kryo.Serializer.class);
            kryo.register(Timestamp.class, dates);
            kryo.register(DaoUtil.TypedParameter.class, bindings);

            assertNotNull(DaoImpl.serializeCacheKey(parserFor(kryo), new Object[] { "key" }));
            assertSame(dates, kryo.getSerializer(Timestamp.class));
            assertSame(bindings, kryo.getSerializer(DaoUtil.TypedParameter.class));
        }

        private static KryoParser parserFor(final Kryo kryo) {
            kryo.setRegistrationRequired(false);
            final KryoParser parser = Mockito.mock(KryoParser.class);
            Mockito.doAnswer(call -> {
                final KryoSerializable key = call.getArgument(0);
                try (Output output = new Output(128, -1)) {
                    key.write(kryo, output);
                    return java.util.Base64.getEncoder().encodeToString(output.toBytes());
                } finally {
                    kryo.reset();
                }
            }).when(parser).serialize(Mockito.any());
            return parser;
        }

        @ParameterizedTest
        @ValueSource(strings = { "class", "id", "warm" })
        void classRegistrationDoesNotMakeOmittedFieldsSafe(final String mode) {
            final var parser = com.landawn.abacus.parser.ParserFactory.createKryoParser();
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
            final var parser = com.landawn.abacus.parser.ParserFactory.createKryoParser();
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
            final String key = DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(0) });
            assertNotNull(key);
            assertNotEquals(key, DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(1) }));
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
            assertDistinctKeys(new java.util.Date(123), new java.util.Date(124));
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
                Arguments.of(java.math.BigInteger.ONE, java.math.BigDecimal.ONE), Arguments.of(new UUID(0, 1), new UUID(0, 1).toString()),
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
            assertNull(key(new DateFormattedKey(new java.util.Date(1))));
            assertNull(key(new ExplicitTypeKey("1")));
            assertNull(key(new RoundedKey(1.2)));
            assertNull(key(new YearKey(new java.util.Date(2))));
            assertNull(key(new ConfiguredKey(ConfiguredCode.FIRST)));
            assertNull(key(new PartlyMaskedKey(PartlyMaskedCode.FIRST)));
        }
    }

    @Test
    void jsonFallbackCountsContainerAndScalarValuesAcrossAllArguments() {
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            // The container itself uses one of the 65,536 visits.
            final List<Integer> values = java.util.Collections.nCopies(65_535, 42);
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
        assertDistinctKeys(java.util.Optional.of(left), java.util.Optional.of(right));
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
        assertNull(key(java.util.Optional.of(text)));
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
        assertDistinctKeys(Filters.eq("id", DaoUtil.TypedParameter.of(new java.util.Date(1), raw)),
                Filters.eq("id", DaoUtil.TypedParameter.of(new java.util.Date(2), raw)));
        assertDistinctKeys(Filters.eq("id", DaoUtil.TypedParameter.of(Code.FIRST, property)),
                Filters.eq("id", DaoUtil.TypedParameter.of(Code.SECOND, property)));
        final List<Object> cyclic = new java.util.ArrayList<>();
        cyclic.add(cyclic);
        assertNull(key(cyclic));
        final Object[] loop = new Object[1];
        loop[0] = loop;
        assertNull(key(loop));
        assertDistinctKeys(first, second);
        if (!kryo) {
            assertNull(key(java.util.Calendar.getInstance()));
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

    // Also called in the no-Kryo JVM. JSON copies of bean properties have the parser's documented precision.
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
}
