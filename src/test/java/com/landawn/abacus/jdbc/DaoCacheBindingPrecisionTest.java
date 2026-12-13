package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.util.EnumType;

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
            final var kryo = new com.esotericsoftware.kryo.Kryo(resolver, null);
            kryo.setRegistrationRequired(false);
            final var parser = Mockito.mock(com.landawn.abacus.parser.KryoParser.class);
            Mockito.doAnswer(call -> {
                final com.esotericsoftware.kryo.KryoSerializable key = call.getArgument(0);
                try (var output = new com.esotericsoftware.kryo.io.Output(128, -1)) {
                    key.write(kryo, output);
                    return java.util.Base64.getEncoder().encodeToString(output.toBytes());
                } finally {
                    kryo.reset();
                }
            }).when(parser).serialize(Mockito.any());

            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { new TransientCode(1) }));
            final String first = DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000001") });
            assertNotNull(first);
            assertNotEquals(first, DaoImpl.serializeCacheKey(parser, new Object[] { Timestamp.valueOf("2020-01-01 00:00:00.000000002") }));
            assertNull(DaoImpl.serializeCacheKey(parser, new Object[] { Map.of("id", new TransientCode(2)) }));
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

    // Also called in the no-Kryo JVM. JSON copies of bean properties have the parser's documented precision.
    static void verifyBindingKeys(final boolean kryo) throws SQLException, IOException {
        verifyUnconsumedArguments();
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:cache_binding_precision_" + UUID.randomUUID());
        final Timestamp first = Timestamp.valueOf("2020-01-01 12:01:01.123456789");
        final Timestamp second = Timestamp.valueOf("2020-01-01 12:01:01.123456790");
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
