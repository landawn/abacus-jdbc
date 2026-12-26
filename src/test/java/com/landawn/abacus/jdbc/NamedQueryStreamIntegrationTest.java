package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;

@Tag("integration")
@Tag("2025")
public class NamedQueryStreamIntegrationTest extends TestBase {

    // ============================================================================
    // Repeated byte streams and character readers with an eager driver (H2)
    // ============================================================================

    @Test
    void repeatedByteStreamsBindCompleteValuesWithAnEagerDriver() throws Exception {
        final byte[] expected = "abc".getBytes(StandardCharsets.US_ASCII);

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:repeated_byte_stream")) {
            for (int occurrences : new int[] { 2, 5 }) {
                for (int variant = 0; variant < 6; variant++) {
                    final boolean hasLength = variant % 2 == 1;
                    final TrackingInputStream input = new TrackingInputStream(hasLength ? "abcTAIL" : "abc");
                    // H2 caches parameter types per SQL string; aliases survive ParsedSql comment removal.
                    try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, repeatedSelect(occurrences, variant))) {
                        bindBytes(query, input, variant, expected.length);
                        query.query((Jdbc.ResultExtractor<Void>) rs -> {
                            rs.next();
                            for (int column = 1; column <= occurrences; column++) {
                                assertArrayEquals(expected, rs.getBytes(column));
                            }
                            return null;
                        });
                    }
                    assertEquals(hasLength ? 4 : 0, input.available());
                    assertFalse(input.closed, "The caller owns the supplied stream");
                }
            }
        }
    }

    @Test
    void repeatedReadersBindCompleteValuesWithAnEagerDriver() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:repeated_reader")) {
            for (int occurrences : new int[] { 2, 5 }) {
                for (int variant = 0; variant < 8; variant++) {
                    final boolean hasLength = variant % 2 == 1;
                    final TrackingReader reader = new TrackingReader(hasLength ? "a\u03b2cTAIL" : "a\u03b2c");
                    try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, repeatedSelect(occurrences, variant))) {
                        bindCharacters(query, reader, variant, 3);
                        query.query((Jdbc.ResultExtractor<Void>) rs -> {
                            rs.next();
                            for (int column = 1; column <= occurrences; column++) {
                                assertEquals("a\u03b2c", rs.getString(column));
                            }
                            return null;
                        });
                    }
                    assertFalse(reader.closed, "The caller owns the supplied reader");
                    assertEquals(hasLength ? 'T' : -1, reader.read());
                }
            }
        }
    }

    // ============================================================================
    // JDBC-typed setObject repeated stream replay
    // ============================================================================

    @ParameterizedTest(name = "{0}, binary={1}")
    @CsvSource({ "SQL_TYPE_NUMBER, true", "SQL_TYPE_NUMBER_WITH_LENGTH, true", "SQL_TYPE, true", "SQL_TYPE_WITH_LENGTH, true", "SQL_TYPE_NUMBER, false",
            "SQL_TYPE_NUMBER_WITH_LENGTH, false", "SQL_TYPE, false", "SQL_TYPE_WITH_LENGTH, false" })
    void setObject_repeatedStream_replaysEveryOccurrence(final JdbcTypedBinding binding, final boolean binary) throws Exception {
        final boolean hasLength = binding == JdbcTypedBinding.SQL_TYPE_NUMBER_WITH_LENGTH || binding == JdbcTypedBinding.SQL_TYPE_WITH_LENGTH;
        final ByteArrayInputStream input = new ByteArrayInputStream((hasLength ? "abcTAIL" : "abc").getBytes(StandardCharsets.US_ASCII));
        final StringReader reader = new StringReader(hasLength ? "a\u03b2cTAIL" : "a\u03b2c");
        final Object value = binary ? input : reader;
        final JDBCType sqlType = binary ? JDBCType.BLOB : JDBCType.CLOB;

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:jdbc_typed_stream");
             NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
            switch (binding) {
                case SQL_TYPE_NUMBER -> query.setObject("payload", value, sqlType.getVendorTypeNumber());
                case SQL_TYPE_NUMBER_WITH_LENGTH -> query.setObject("payload", value, sqlType.getVendorTypeNumber(), 3);
                case SQL_TYPE -> query.setObject("payload", value, sqlType);
                case SQL_TYPE_WITH_LENGTH -> query.setObject("payload", value, sqlType, 3);
            }
            query.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                for (int column = 1; column <= 2; column++) {
                    if (binary) {
                        assertArrayEquals("abc".getBytes(StandardCharsets.US_ASCII), result.getBytes(column));
                    } else {
                        assertEquals("a\u03b2c", result.getString(column));
                    }
                }
                assertFalse(result.next());
                return null;
            });
        }
        if (binary) {
            assertEquals(hasLength ? 4 : 0, input.available());
        } else {
            assertEquals(hasLength ? 'T' : -1, reader.read());
        }
    }

    // ============================================================================
    // Object, Map, Bean, and Batch stream replay
    // ============================================================================

    @ParameterizedTest(name = "setParameters_repeatedBinaryStream_replaysEveryOccurrence: {0}")
    @EnumSource(ObjectBinding.class)
    void setParameters_repeatedBinaryStream_replaysEveryOccurrence(final ObjectBinding binding) throws Exception {
        final byte[] expected = { 1, 2, 3 };
        final InputStream input = new ByteArrayInputStream(expected);

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:object_bytes");
             NamedQuery query = JdbcUtil.prepareNamedQuery(connection,
                     binding == ObjectBinding.REPEATED_PROPERTY_SINGLE_OCCURRENCE ? "select :payload" : "select :payload, :payload")) {
            switch (binding) {
                case OBJECT -> query.setObject("payload", input);
                case TYPED_OBJECT -> query.setObject("payload", input, Type.of(InputStream.class));
                case MAP -> query.setParameters(Map.of("payload", input));
                case BEAN -> query.setParameters(new StreamBean(input));
                case SELECTED_PROPERTY -> query.setParameters(new StreamBean(input), List.of("payload"));
                case REPEATED_PROPERTY, REPEATED_PROPERTY_SINGLE_OCCURRENCE -> query.setParameters(new StreamBean(input), List.of("payload", "payload"));
            }
            query.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                assertArrayEquals(expected, result.getBytes(1));
                if (binding != ObjectBinding.REPEATED_PROPERTY_SINGLE_OCCURRENCE) {
                    assertArrayEquals(expected, result.getBytes(2));
                }
                assertFalse(result.next());
                return null;
            });
        }
    }

    @ParameterizedTest(name = "setParameters_repeatedReader_replaysEveryOccurrence: {0}")
    @EnumSource(ObjectBinding.class)
    void setParameters_repeatedReader_replaysEveryOccurrence(final ObjectBinding binding) throws Exception {
        final Reader reader = new StringReader("a\u03b2c");

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:object_readers");
             NamedQuery query = JdbcUtil.prepareNamedQuery(connection,
                     binding == ObjectBinding.REPEATED_PROPERTY_SINGLE_OCCURRENCE ? "select :payload" : "select :payload, :payload")) {
            switch (binding) {
                case OBJECT -> query.setObject("payload", reader);
                case TYPED_OBJECT -> query.setObject("payload", reader, Type.of(Reader.class));
                case MAP -> query.setParameters(Map.of("payload", reader));
                case BEAN -> query.setParameters(new ReaderBean(reader));
                case SELECTED_PROPERTY -> query.setParameters(new ReaderBean(reader), List.of("payload"));
                case REPEATED_PROPERTY, REPEATED_PROPERTY_SINGLE_OCCURRENCE -> query.setParameters(new ReaderBean(reader), List.of("payload", "payload"));
            }
            query.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                assertEquals("a\u03b2c", result.getString(1));
                if (binding != ObjectBinding.REPEATED_PROPERTY_SINGLE_OCCURRENCE) {
                    assertEquals("a\u03b2c", result.getString(2));
                }
                assertFalse(result.next());
                return null;
            });
        }
    }

    @ParameterizedTest(name = "setObject_namedStreamType_replaysEveryOccurrence: {0}")
    @ValueSource(strings = { "BinaryStream", "AsciiStream", "ClobAsciiStream", "CharacterStream", "NCharacterStream" })
    void setObject_namedStreamType_replaysEveryOccurrence(final String typeName) throws Exception {
        final boolean bytes = typeName.endsWith("Stream") && !typeName.contains("Character");
        final Object value = bytes ? new ByteArrayInputStream("abc".getBytes(StandardCharsets.US_ASCII)) : new StringReader("abc");

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:named_stream_types");
             NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
            query.setObject("payload", value, Type.of(typeName));
            query.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                assertEquals("abc", bytes ? new String(result.getBytes(1), StandardCharsets.US_ASCII) : result.getString(1));
                assertEquals("abc", bytes ? new String(result.getBytes(2), StandardCharsets.US_ASCII) : result.getString(2));
                assertFalse(result.next());
                return null;
            });
        }
    }

    @ParameterizedTest(name = "addBatchParameters_streamRows_usesIndependentBuffers: {0}")
    @EnumSource(BatchBinding.class)
    void addBatchParameters_streamRows_usesIndependentBuffers(final BatchBinding binding) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:object_stream_batch");
             Statement statement = connection.createStatement()) {
            statement.execute("create table items (a varbinary, b varbinary)");
            final InputStream first = new ByteArrayInputStream(new byte[] { 1 });
            final InputStream second = new ByteArrayInputStream(new byte[] { 2 });
            try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "insert into items values (:payload, :payload)")) {
                switch (binding) {
                    case MAP -> query.addBatchParameters(List.of(Map.of("payload", first), Map.of("payload", second)));
                    case BEAN -> query.addBatchParameters(List.of(new StreamBean(first), new StreamBean(second)));
                    case TYPED_COLLECTION -> query.addBatchParameters(List.of(first, second), InputStream.class);
                    case TYPED_ITERATOR -> query.addBatchParameters(List.of(first, second).iterator(), InputStream.class);
                }
                query.batchUpdate();
            }
            try (ResultSet result = statement.executeQuery("select a, b from items order by a")) {
                for (byte expected : new byte[] { 1, 2 }) {
                    assertTrue(result.next());
                    assertArrayEquals(new byte[] { expected }, result.getBytes(1));
                    assertArrayEquals(new byte[] { expected }, result.getBytes(2));
                }
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void explicitCustomStreamTypesKeepTheirOwnBindingSemantics() throws Exception {
        final Type<InputStream> customType = mock(Type.class);
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        doAnswer(call -> {
            assertSame(input, call.getArgument(2));
            ((PreparedStatement) call.getArgument(0)).setString(call.getArgument(1), "custom");
            return null;
        }).when(customType).set(any(PreparedStatement.class), anyInt(), any(InputStream.class));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:custom_stream");
             NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
            query.setObject("payload", input, customType);
            query.query((Jdbc.ResultExtractor<Void>) result -> {
                result.next();
                assertEquals("custom", result.getString(1));
                assertEquals("custom", result.getString(2));
                assertFalse(result.next());
                return null;
            });
        }
        assertEquals(3, input.available());
    }

    @ParameterizedTest(name = "setParameters_streamBean_readsEachPropertyOnce: {0}")
    @EnumSource(BeanBinding.class)
    void setParameters_streamBean_readsEachPropertyOnce(final BeanBinding binding) throws Exception {
        final CountingStreamBean first = new CountingStreamBean();
        final CountingStreamBean second = new CountingStreamBean();
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:counted_stream");
             Statement statement = connection.createStatement()) {
            statement.execute("create table items (a varbinary, b varbinary)");
            try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "insert into items values (:payload, :payload)")) {
                if (binding == BeanBinding.BEAN) {
                    query.setParameters(first);
                    query.update();
                } else if (binding == BeanBinding.SELECTED_PROPERTIES) {
                    query.setParameters(first, List.of("payload", "payload"));
                    query.update();
                } else {
                    query.addBatchParameters(List.of(first, second));
                    query.batchUpdate();
                    assertEquals(1, second.getterCalls);
                }
                assertEquals(1, first.getterCalls);
            }
            try (ResultSet result = statement.executeQuery("select a, b from items")) {
                int rowCount = 0;
                while (result.next()) {
                    rowCount++;
                    assertArrayEquals(new byte[] { 1, 2, 3 }, result.getBytes(1));
                    assertArrayEquals(new byte[] { 1, 2, 3 }, result.getBytes(2));
                }
                assertEquals(binding == BeanBinding.BATCH ? 2 : 1, rowCount);
            }
        }
    }

    // ============================================================================
    // Stream supertype and erased generic bean/record properties
    // ============================================================================

    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void repeatedBinaryStreamOfAStreamSupertypePropertyIsReplayed(final boolean generic) throws Exception {
        final byte[] expected = { 1, 2, 3 };

        for (final boolean selectedNames : new boolean[] { false, true }) {
            final Object bean = beanOf(generic, new ByteArrayInputStream(expected));

            try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_bytes");
                 NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
                if (selectedNames) {
                    query.setParameters(bean, List.of("payload"));
                } else {
                    query.setParameters(bean);
                }

                query.query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertArrayEquals(expected, result.getBytes(1));
                    assertArrayEquals(expected, result.getBytes(2));
                    assertFalse(result.next());
                    return null;
                });
            }
        }
    }

    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void repeatedReaderOfAStreamSupertypePropertyIsReplayed(final boolean generic) throws Exception {
        for (final boolean selectedNames : new boolean[] { false, true }) {
            final Object bean = beanOf(generic, new StringReader("abc"));

            try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_readers");
                 NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
                if (selectedNames) {
                    query.setParameters(bean, List.of("payload"));
                } else {
                    query.setParameters(bean);
                }

                query.query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertEquals("abc", result.getString(1));
                    assertEquals("abc", result.getString(2));
                    assertFalse(result.next());
                    return null;
                });
            }
        }
    }

    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void jdbcUtilNamedSqlBindsAStreamSupertypePropertyAsAStream(final boolean generic) throws Exception {
        final byte[] expected = { 4, 5, 6 };

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_jdbcutil")) {
            JdbcUtil.executeUpdate(connection, "create table payloads (id int primary key, a varbinary(16), b varbinary(16))");
            assertEquals(1, JdbcUtil.executeUpdate(connection, "insert into payloads (id, a, b) values (1, :payload, :payload)",
                    beanOf(generic, new ByteArrayInputStream(expected))));

            try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select a, b from payloads where id = :id")) {
                query.setInt("id", 1).query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertArrayEquals(expected, result.getBytes(1));
                    assertArrayEquals(expected, result.getBytes(2));
                    return null;
                });
            }
        }
    }

    @Test
    void genericRecordWithObjectErasedStreamPropertyBuffersRepeatedPlaceholder() throws Exception {
        final byte[] expected = "repeated-stream-payload".getBytes(StandardCharsets.UTF_8);

        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:named_query_generic_stream;DB_CLOSE_DELAY=-1");
             Statement ddl = conn.createStatement()) {
            ddl.execute("CREATE TABLE stream_pair (id INT PRIMARY KEY, first_blob BLOB, second_blob BLOB)");

            try (NamedQuery q1 = JdbcUtil.prepareNamedQuery(conn, "INSERT INTO stream_pair (id, first_blob, second_blob) VALUES (1, :data, :data)")) {
                final GenericBox<InputStream> box1 = new GenericBox<>(new ByteArrayInputStream(expected));
                q1.setParameters(box1).insert();
            }

            try (NamedQuery q2 = JdbcUtil.prepareNamedQuery(conn, "INSERT INTO stream_pair (id, first_blob, second_blob) VALUES (2, :data, :data)")) {
                final GenericBox<InputStream> box2 = new GenericBox<>(new ByteArrayInputStream(expected));
                q2.setParameters(box2, List.of("data")).insert();
            }

            try (ResultSet rs = ddl.executeQuery("SELECT id, first_blob, second_blob FROM stream_pair ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertArrayEquals(expected, rs.getBytes(2));
                assertArrayEquals(expected, rs.getBytes(3));

                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertArrayEquals(expected, rs.getBytes(2));
                assertArrayEquals(expected, rs.getBytes(3));
            }
        }
    }

    private static String repeatedSelect(final int occurrences, final int variant) {
        return "select " + java.util.stream.IntStream.rangeClosed(1, occurrences)
                .mapToObj(column -> ":payload as v" + variant + "_" + column)
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static void bindBytes(final NamedQuery query, final InputStream input, final int variant, final long length) throws SQLException {
        switch (variant) {
            case 0 -> query.setAsciiStream("payload", input);
            case 1 -> query.setAsciiStream("payload", input, length);
            case 2 -> query.setBinaryStream("payload", input);
            case 3 -> query.setBinaryStream("payload", input, length);
            case 4 -> query.setBlob("payload", input);
            default -> query.setBlob("payload", input, length);
        }
    }

    private static void bindCharacters(final NamedQuery query, final Reader reader, final int variant, final long length) throws SQLException {
        switch (variant) {
            case 0 -> query.setCharacterStream("payload", reader);
            case 1 -> query.setCharacterStream("payload", reader, length);
            case 2 -> query.setNCharacterStream("payload", reader);
            case 3 -> query.setNCharacterStream("payload", reader, length);
            case 4 -> query.setClob("payload", reader);
            case 5 -> query.setClob("payload", reader, length);
            case 6 -> query.setNClob("payload", reader);
            default -> query.setNClob("payload", reader, length);
        }
    }

    private static Object beanOf(final boolean generic, final Closeable payload) {
        if (generic) {
            final GenericPayloadBean<Closeable> bean = new GenericPayloadBean<>();
            bean.setPayload(payload);
            return bean;
        }

        final CloseablePayloadBean bean = new CloseablePayloadBean();
        bean.setPayload(payload);
        return bean;
    }

    public record GenericBox<T>(T data) {
    }

    public static class CloseablePayloadBean {
        private Closeable payload;

        public Closeable getPayload() {
            return payload;
        }

        public void setPayload(final Closeable payload) {
            this.payload = payload;
        }
    }

    public static class GenericPayloadBean<T> {
        private T payload;

        public T getPayload() {
            return payload;
        }

        public void setPayload(final T payload) {
            this.payload = payload;
        }
    }

    public static final class CountingStreamBean {
        private int getterCalls;

        public InputStream getPayload() {
            getterCalls++;
            return new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        }

        public void setPayload(final InputStream payload) {
        }
    }

    public static final class StreamBean {
        private InputStream payload;

        public StreamBean() {
        }

        StreamBean(final InputStream payload) {
            this.payload = payload;
        }

        public InputStream getPayload() {
            return payload;
        }

        public void setPayload(final InputStream payload) {
            this.payload = payload;
        }
    }

    public static final class ReaderBean {
        private Reader payload;

        public ReaderBean() {
        }

        ReaderBean(final Reader payload) {
            this.payload = payload;
        }

        public Reader getPayload() {
            return payload;
        }

        public void setPayload(final Reader payload) {
            this.payload = payload;
        }
    }

    private static final class TrackingInputStream extends ByteArrayInputStream {
        private boolean closed;

        TrackingInputStream(final String text) {
            super(text.getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TrackingReader extends StringReader {
        private boolean closed;

        TrackingReader(final String text) {
            super(text);
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }

    private enum JdbcTypedBinding {
        SQL_TYPE_NUMBER, SQL_TYPE_NUMBER_WITH_LENGTH, SQL_TYPE, SQL_TYPE_WITH_LENGTH
    }

    private enum ObjectBinding {
        OBJECT, TYPED_OBJECT, MAP, BEAN, SELECTED_PROPERTY, REPEATED_PROPERTY, REPEATED_PROPERTY_SINGLE_OCCURRENCE
    }

    private enum BatchBinding {
        MAP, BEAN, TYPED_COLLECTION, TYPED_ITERATOR
    }

    private enum BeanBinding {
        BEAN, SELECTED_PROPERTIES, BATCH
    }
}
