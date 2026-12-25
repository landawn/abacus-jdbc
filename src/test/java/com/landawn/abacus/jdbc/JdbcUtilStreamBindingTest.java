package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.function.Supplier;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockMakers;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.BinaryStreamType;
import com.landawn.abacus.type.CharacterStreamType;
import com.landawn.abacus.type.InputStreamType;
import com.landawn.abacus.type.ReaderType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;

@Tag("2025")
class JdbcUtilStreamBindingTest extends TestBase {

    private static final class ApplicationInput extends ByteArrayInputStream {
        ApplicationInput() {
            super(new byte[] { 7 });
        }
    }

    private static final class ApplicationText extends StringReader {
        ApplicationText() {
            super("data");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "positional", "indices", "list", "named", "namedMap", "namedBind", "call", "callMap", "callBind", "jdbc", "namedSingle",
            "namedBatch", "jdbcSingle", "iteratorSingle" })
    void rawInputsDoNotRegisterAnApplicationTypeForEveryPlainStreamImplementation(final String path) throws Exception {
        final CallableStatement stmt = mock(CallableStatement.class);
        final ParsedSql sql = ParsedSql.parse("SELECT :bytes, :text");
        try (ApplicationInput bytes = new ApplicationInput();
             ApplicationText text = new ApplicationText()) {
            final Object[] args = { bytes, text };
            final int[] indexes = { 0, 1 };
            final String[] names = { "bytes", "text" };
            final Map<String, Object> map = Map.of("bytes", bytes, "text", text);

            switch (path) {
                case "positional" -> new PreparedQuery(stmt).setObject(1, bytes).setObject(2, text);
                case "indices" -> new PreparedQuery(stmt).setObjectForIndices(bytes, 1, 3).setObjectForIndices(text, 2, 4);
                case "list" -> new PreparedQuery(stmt).setParameters(List.of(bytes, text));
                case "named" -> new NamedQuery(stmt, sql).setObject("bytes", bytes).setObject("text", text);
                case "namedMap" -> new NamedQuery(stmt, sql).setMapParameters(map);
                case "namedBind" -> new NamedQuery(stmt, sql).bindArguments(args, indexes, names);
                case "call" -> new CallableQuery(stmt).setObject("bytes", bytes).setObject("text", text);
                case "callMap" -> new CallableQuery(stmt).setMapParameters(map);
                case "callBind" -> new CallableQuery(stmt).bindArguments(args, indexes, names);
                case "jdbc" -> JdbcUtil.setParameters(sql, stmt, new Object[] { map });
                case "namedSingle" -> {
                    new NamedQuery(stmt, ParsedSql.parse("SELECT :bytes")).setParameters(bytes);
                    new NamedQuery(stmt, ParsedSql.parse("SELECT :text")).setParameters(text);
                }
                case "namedBatch" -> new NamedQuery(stmt, ParsedSql.parse("SELECT :value")).addBatchParameters(List.of(bytes, text));
                case "iteratorSingle" -> new PreparedQuery(stmt).addBatchParameters(List.of(bytes, text).iterator());
                case "jdbcSingle" -> {
                    JdbcUtil.setParameters(ParsedSql.parse("SELECT :bytes"), stmt, new Object[] { bytes });
                    JdbcUtil.setParameters(ParsedSql.parse("SELECT :text"), stmt, new Object[] { text });
                }
                default -> throw new AssertionError(path);
            }

            if (path.startsWith("call")) {
                verify(stmt).setBinaryStream("bytes", bytes);
                verify(stmt).setCharacterStream("text", text);
            } else if (path.equals("indices")) {
                verify(stmt).setBinaryStream(org.mockito.ArgumentMatchers.eq(3), any(InputStream.class));
                verify(stmt).setCharacterStream(org.mockito.ArgumentMatchers.eq(4), any(Reader.class));
            } else {
                verify(stmt).setBinaryStream(1, bytes);
                verify(stmt).setCharacterStream(path.endsWith("Single") || path.equals("namedBatch") ? 1 : 2, text);
            }
            assertNull(TypeFactory.getTypeIfPresent(ApplicationInput.class.getCanonicalName()));
            assertNull(TypeFactory.getTypeIfPresent(ApplicationText.class.getCanonicalName()));
        }
    }

    public static final class InputWithProperties extends ByteArrayInputStream {
        private String label = "payload";

        public InputWithProperties() {
            super(new byte[] { 1 });
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aMatchingBeanPropertyStillTakesPrecedenceOverTheWholeStream(final boolean named) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (InputWithProperties input = new InputWithProperties()) {
            for (final String name : List.of("label", "bytes")) {
                final ParsedSql sql = ParsedSql.parse("SELECT :" + name);
                if (named) {
                    new NamedQuery(stmt, sql).setParameters(input);
                } else {
                    JdbcUtil.setParameters(sql, stmt, new Object[] { input });
                }
            }

            verify(stmt).setString(1, "payload");
            verify(stmt).setBinaryStream(1, input);
            assertEquals(1, input.read());
        }
    }

    static final class EncodedInput extends ByteArrayInputStream {
        int bindings;

        static {
            // An existing handler under the canonical name must win over the default stream binding.
            TypeFactory.registerType(EncodedInput.class.getCanonicalName(), new AbstractType<EncodedInput>("EncodedJdbcInput") {
                @Override
                public Class<EncodedInput> javaType() {
                    return EncodedInput.class;
                }

                @Override
                public String stringOf(final EncodedInput value) {
                    return "converted";
                }

                @Override
                public EncodedInput valueOf(final String str) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void set(final PreparedStatement statement, final int index, final EncodedInput value) throws SQLException {
                    value.bindings++;
                    statement.setString(index, stringOf(value));
                }
            });
        }

        EncodedInput() {
            super(new byte[] { 1 });
        }
    }

    @Test
    void registeredRuntimeStreamTypeStillControlsRepeatedBindings() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        try (EncodedInput input = new EncodedInput();
             PreparedQuery query = new PreparedQuery(statement)) {
            query.setParameters(List.of(input, input));
            verify(statement).setString(1, "converted");
            verify(statement).setString(2, "converted");
            assertEquals(2, input.bindings);
            assertEquals(1, input.read());
        }
    }

    @Test
    void builtInBindingsMatchTheirValueFamilyWithoutReading() throws Exception {
        final List<Type<?>> byteTypes = List.of(Type.of(InputStream.class), Type.of("BlobInputStream"), Type.of("AsciiStream"), Type.of("BinaryStream"),
                Type.of("ClobAsciiStream"));
        final List<Type<?>> characterTypes = List.of(Type.of(Reader.class), Type.of("ClobReader"), Type.of("NClobReader"), Type.of("CharacterStream"),
                Type.of("NCharacterStream"));

        try (TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2 }, false);
             TrackingReader reader = new TrackingReader("ab", false)) {
            for (final Type<?> type : byteTypes) {
                assertTrue(JdbcUtil.usesBuiltInStreamBinding(input, type), type.getClass().getSimpleName());
                assertFalse(JdbcUtil.usesBuiltInStreamBinding(reader, type));
                assertFalse(JdbcUtil.usesBuiltInStreamBinding(null, type));
            }
            for (final Type<?> type : characterTypes) {
                assertTrue(JdbcUtil.usesBuiltInStreamBinding(reader, type), type.getClass().getSimpleName());
                assertFalse(JdbcUtil.usesBuiltInStreamBinding(input, type));
                assertFalse(JdbcUtil.usesBuiltInStreamBinding(null, type));
            }
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(input, null));
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(reader, null));
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(input, Type.of(String.class)));
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(reader, Type.of(String.class)));
            assertFalse(JdbcUtil.usesBuiltInStreamBinding("ab", Type.of(Reader.class)));
            assertEquals(0, input.bulkReads + input.singleReads);
            assertEquals(0, reader.bulkReads + reader.singleReads);
        }
    }

    @Test
    void customSubclassesRetainTheirOwnBindingPolicy() {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
        final Reader reader = new StringReader("a");

        for (final Class<? extends Type<?>> baseType : List.of(InputStreamType.class, BinaryStreamType.class, ReaderType.class, CharacterStreamType.class)) {
            // Their constructors are package-private. Force an actual subclass: an inline mock would keep the built-in class.
            final Type<?> customType = mock(baseType, withSettings().mockMaker(MockMakers.SUBCLASS));
            assertTrue(baseType.isInstance(customType));
            assertNotEquals(baseType, customType.getClass());
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(input, customType), baseType.getSimpleName());
            assertFalse(JdbcUtil.usesBuiltInStreamBinding(reader, customType), baseType.getSimpleName());
        }
    }

    @Test
    void boundedByteCopiesHaveIndependentCursorsAndLeaveTheSourceOpen() throws Exception {
        try (TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2, 3, 4, 5, 6 }, false)) {
            assertEquals(1, input.read());
            final Supplier<InputStream> copies = JdbcUtil.bufferForRepeatedBinding((InputStream) input, 3);
            assertEquals(5, input.read());

            try (InputStream first = copies.get();
                 InputStream second = copies.get()) {
                assertNotSame(first, second);
                assertNotSame(input, first);
                assertEquals(2, first.read());
                assertArrayEquals(new byte[] { 2, 3, 4 }, second.readAllBytes());
                assertArrayEquals(new byte[] { 3, 4 }, first.readAllBytes());
            }
            try (InputStream later = copies.get()) {
                assertArrayEquals(new byte[] { 2, 3, 4 }, later.readAllBytes());
            }
            assertFalse(input.closed);
            assertEquals(6, input.read());
        }
    }

    @Test
    void boundedReaderCopiesCountCharactersAndLeaveTheSourceOpen() throws Exception {
        try (TrackingReader reader = new TrackingReader("x\u03b2\uD83D\uDE00zTAIL", false)) {
            assertEquals('x', reader.read());
            final Supplier<Reader> copies = JdbcUtil.bufferForRepeatedBinding((Reader) reader, 3);
            assertEquals('z', reader.read());

            try (Reader first = copies.get();
                 Reader second = copies.get()) {
                assertNotSame(first, second);
                assertNotSame(reader, first);
                assertEquals('\u03b2', first.read());
                assertEquals("\u03b2\uD83D\uDE00", readString(second));
                assertEquals("\uD83D\uDE00", readString(first));
            }
            try (Reader later = copies.get()) {
                assertEquals("\u03b2\uD83D\uDE00", readString(later));
            }
            assertFalse(reader.closed);
            assertEquals('T', reader.read());
        }
    }

    @Test
    void zeroLengthCreatesEmptyCopiesWithoutReadingOrClosing() throws Exception {
        try (TrackingInputStream input = new TrackingInputStream(new byte[] { 1 }, false);
             TrackingReader reader = new TrackingReader("a", false)) {
            final Supplier<InputStream> byteCopies = JdbcUtil.bufferForRepeatedBinding((InputStream) input, 0);
            final Supplier<Reader> characterCopies = JdbcUtil.bufferForRepeatedBinding((Reader) reader, 0);
            try (InputStream bytes = byteCopies.get();
                 Reader characters = characterCopies.get()) {
                assertEquals(-1, bytes.read());
                assertEquals(-1, characters.read());
            }
            assertEquals(0, input.bulkReads + input.singleReads);
            assertEquals(0, reader.bulkReads + reader.singleReads);
            assertFalse(input.closed);
            assertFalse(reader.closed);
            assertEquals(1, input.read());
            assertEquals('a', reader.read());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 1023, 1024, 1025, 8191, 8192, 8193, 16385 })
    void repeatedBinding_fragmentedInputAtBufferBoundaries_stopsExactlyAtLimit(final int limit) throws Exception {
        final byte[] bytes = new byte[limit + 1];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        final String text = "x\u03b2".repeat(limit / 2 + 1);
        try (InputStream input = new ByteArrayInputStream(bytes) {
            @Override
            public int read(final byte[] dst, final int off, final int len) {
                return super.read(dst, off, Math.min(len, 13));
            }
        };
             Reader reader = new StringReader(text) {
                 @Override
                 public int read(final char[] dst, final int off, final int len) throws IOException {
                     return super.read(dst, off, Math.min(len, 17));
                 }
             }) {
            final Supplier<InputStream> binary = JdbcUtil.bufferForRepeatedBinding(input, limit);
            final Supplier<Reader> characters = JdbcUtil.bufferForRepeatedBinding(reader, limit);
            assertEquals(Byte.toUnsignedInt(bytes[limit]), input.read());
            assertEquals(text.charAt(limit), reader.read());

            for (int i = 0; i < 2; i++) {
                try (InputStream replay = binary.get();
                     Reader replayText = characters.get()) {
                    assertArrayEquals(java.util.Arrays.copyOf(bytes, limit), replay.readAllBytes());
                    assertEquals(text.substring(0, limit), readString(replayText));
                }
            }
        }
    }

    @Test
    void lengthBeyondEofCopiesAllRemainingDataAcrossMultipleChunks() throws Exception {
        final byte[] expectedBytes = new byte[20017];
        for (int i = 0; i < expectedBytes.length; i++) {
            expectedBytes[i] = (byte) (i % 251);
        }
        final String expectedText = "a\u03b2".repeat(10009);

        try (TrackingInputStream input = new TrackingInputStream(expectedBytes, false);
             TrackingReader reader = new TrackingReader(expectedText, false)) {
            final Supplier<InputStream> byteCopies = JdbcUtil.bufferForRepeatedBinding((InputStream) input, Long.MAX_VALUE);
            final Supplier<Reader> characterCopies = JdbcUtil.bufferForRepeatedBinding((Reader) reader, Long.MAX_VALUE);
            try (InputStream bytes = byteCopies.get();
                 Reader characters = characterCopies.get()) {
                assertArrayEquals(expectedBytes, bytes.readAllBytes());
                assertEquals(expectedText, readString(characters));
            }
            assertEquals(-1, input.read());
            assertEquals(-1, reader.read());
            assertFalse(input.closed);
            assertFalse(reader.closed);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 4095, 4096, 4097, 8192, 8193 })
    void repeatedBinding_unknownLength_detachesReplaysFromReadBuffers(final int size) throws Exception {
        final byte[] expected = new byte[size];
        java.util.Arrays.fill(expected, (byte) 19);
        final String text = "\u03b2".repeat(size);
        final var input = new ByteArrayInputStream(expected) {
            private byte[] scratch;

            @Override
            public int read(final byte[] dst, final int off, final int len) {
                scratch = dst;
                return super.read(dst, off, len);
            }
        };
        final var reader = new StringReader(text) {
            private char[] scratch;

            @Override
            public int read(final char[] dst, final int off, final int len) throws IOException {
                scratch = dst;
                return super.read(dst, off, len);
            }
        };

        final Supplier<InputStream> bytes = JdbcUtil.bufferForRepeatedBinding((InputStream) input, Long.MAX_VALUE);
        final Supplier<Reader> characters = JdbcUtil.bufferForRepeatedBinding((Reader) reader, Long.MAX_VALUE);
        java.util.Arrays.fill(input.scratch, (byte) 0);
        java.util.Arrays.fill(reader.scratch, 'x');
        try (InputStream replay = bytes.get();
             Reader replayText = characters.get()) {
            assertArrayEquals(expected, replay.readAllBytes());
            assertEquals(text, readString(replayText));
        }
    }

    @Test
    void zeroBulkReadsFallBackToSingleReadsAndStopAtEof() throws Exception {
        final byte[] expectedBytes = { 0, 1, (byte) 255 };
        final String expectedText = "\u0000\u03b2z";

        try (TrackingInputStream input = new TrackingInputStream(expectedBytes, true);
             TrackingReader reader = new TrackingReader(expectedText, true)) {
            final Supplier<InputStream> byteCopies = JdbcUtil.bufferForRepeatedBinding((InputStream) input, Long.MAX_VALUE);
            final Supplier<Reader> characterCopies = JdbcUtil.bufferForRepeatedBinding((Reader) reader, Long.MAX_VALUE);
            try (InputStream bytes = byteCopies.get();
                 Reader characters = characterCopies.get()) {
                assertArrayEquals(expectedBytes, bytes.readAllBytes());
                assertEquals(expectedText, readString(characters));
            }
            assertEquals(expectedBytes.length + 1, input.singleReads);
            assertEquals(expectedText.length() + 1, reader.singleReads);
            assertFalse(input.closed);
            assertFalse(reader.closed);
        }
    }

    @Test
    void bulkAndFallbackIoFailuresPreserveTheCauseWithoutClosingTheSource() throws Exception {
        for (final boolean fallback : new boolean[] { false, true }) {
            final IOException inputFailure = new IOException("input failure, fallback=" + fallback);
            final InputStream input = mock(InputStream.class);
            when(input.read(any(byte[].class), anyInt(), anyInt())).thenAnswer(call -> {
                if (fallback) {
                    return 0;
                }
                throw inputFailure;
            });
            when(input.read()).thenThrow(inputFailure);
            final SQLException inputThrown = assertThrows(SQLException.class, () -> JdbcUtil.bufferForRepeatedBinding(input, Long.MAX_VALUE));
            assertSame(inputFailure, inputThrown.getCause());
            verify(input, never()).close();

            final IOException readerFailure = new IOException("reader failure, fallback=" + fallback);
            final Reader reader = mock(Reader.class);
            when(reader.read(any(char[].class), anyInt(), anyInt())).thenAnswer(call -> {
                if (fallback) {
                    return 0;
                }
                throw readerFailure;
            });
            when(reader.read()).thenThrow(readerFailure);
            final SQLException readerThrown = assertThrows(SQLException.class, () -> JdbcUtil.bufferForRepeatedBinding(reader, Long.MAX_VALUE));
            assertSame(readerFailure, readerThrown.getCause());
            verify(reader, never()).close();
        }
    }

    private static String readString(final Reader reader) throws IOException {
        final StringWriter result = new StringWriter();
        reader.transferTo(result);
        return result.toString();
    }

    private static final class TrackingInputStream extends ByteArrayInputStream {
        private final boolean zeroBulkReads;
        private int bulkReads;
        private int singleReads;
        private boolean closed;

        TrackingInputStream(final byte[] bytes, final boolean zeroBulkReads) {
            super(bytes);
            this.zeroBulkReads = zeroBulkReads;
        }

        @Override
        public synchronized int read(final byte[] bytes, final int offset, final int length) {
            bulkReads++;
            if (zeroBulkReads) {
                // Bound the fixture so a broken fallback fails instead of leaving the test in a busy loop.
                assertTrue(bulkReads <= 32, "Buffering did not make progress after a zero-byte read");
                return 0;
            }
            return super.read(bytes, offset, length);
        }

        @Override
        public synchronized int read() {
            singleReads++;
            return super.read();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TrackingReader extends StringReader {
        private final boolean zeroBulkReads;
        private int bulkReads;
        private int singleReads;
        private boolean closed;

        TrackingReader(final String text, final boolean zeroBulkReads) {
            super(text);
            this.zeroBulkReads = zeroBulkReads;
        }

        @Override
        public int read(final char[] characters, final int offset, final int length) throws IOException {
            bulkReads++;
            if (zeroBulkReads) {
                assertTrue(bulkReads <= 32, "Buffering did not make progress after a zero-character read");
                return 0;
            }
            return super.read(characters, offset, length);
        }

        @Override
        public int read() throws IOException {
            singleReads++;
            return super.read();
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }

    // ---- Repeated Stream & Holder Replay ----

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void positionalRowsCaptureMutableHoldersBeforeAdvancing(final boolean batch, final boolean randomAccess) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream first = new ByteArrayInputStream(new byte[] { 1 });
        final InputStream second = new ByteArrayInputStream(new byte[] { 2 });
        final Holder<InputStream> holder = Holder.of(first);
        class LazyRow extends AbstractList<Holder<InputStream>> {
            @Override
            public Holder<InputStream> get(final int index) {
                holder.setValue(index == 0 ? first : second);
                return holder;
            }

            @Override
            public int size() {
                return 2;
            }
        }
        class IndexedRow extends LazyRow implements RandomAccess {
        }
        final List<?> row = randomAccess ? new IndexedRow() : new LazyRow();
        final String sql = "INSERT INTO sample VALUES (?, ?)";
        if (batch) {
            final Connection connection = mock(Connection.class);
            when(connection.prepareStatement(sql)).thenReturn(stmt);
            JdbcUtil.prepareBatchStmt(connection, sql, List.of(row));
            verify(stmt).addBatch();
        } else {
            JdbcUtil.setParameters(ParsedSql.parse(sql), stmt, new Object[] { row });
        }

        verify(stmt).setBinaryStream(1, first);
        verify(stmt).setBinaryStream(2, second);
    }

    @Test
    void differentNamesCanReuseAMutableHolderWithoutReplacingEarlierValues() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream first = new ByteArrayInputStream(new byte[] { 1 });
        final InputStream second = new ByteArrayInputStream(new byte[] { 2 });
        final Holder<InputStream> holder = Holder.of(first);
        final Map<String, Object> row = new java.util.HashMap<>(Map.of("a", holder, "b", holder)) {
            @Override
            public Object get(final Object key) {
                if ("b".equals(key)) {
                    holder.setValue(second);
                }
                return super.get(key);
            }
        };

        JdbcUtil.setParameters(ParsedSql.parse("select :a, :b, :a"), stmt, new Object[] { row });

        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        verify(stmt, times(3)).setBinaryStream(anyInt(), inputs.capture());
        final List<InputStream> bound = inputs.getAllValues();
        assertEquals(1, bound.get(0).read());
        assertSame(second, bound.get(1), "The unshared value stays lazy");
        assertEquals(1, bound.get(2).read());
        assertEquals(2, second.read());
    }

    @Tag("integration")
    @Test
    void directAndBatchExecutionReplayNamedStreamsAndReaders() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            for (int kind = 0; kind < 4; kind++) {
                try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:raw_replay");
                     Statement stmt = conn.createStatement()) {
                    stmt.execute("create table t(a varbinary, b varbinary, c clob, d clob)");
                    final Object parameters = repeatedStreamParameters(kind);
                    final String sql = "insert into t values (:p, :p, :r, :r)";
                    if (mode == 0) {
                        assertEquals(1, JdbcUtil.executeUpdate(conn, sql, parameters));
                    } else if (mode == 1) {
                        assertEquals(2, JdbcUtil.executeBatchUpdate(conn, sql, List.of(parameters, repeatedStreamParameters(kind)), 1));
                    } else {
                        assertEquals(2, JdbcUtil.executeLargeBatchUpdate(conn, sql, List.of(parameters, repeatedStreamParameters(kind)), 1));
                    }
                    try (ResultSet rows = stmt.executeQuery("select * from t")) {
                        int count = 0;
                        while (rows.next()) {
                            assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getBytes(1));
                            assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getBytes(2));
                            assertEquals("a\u03b2c", rows.getString(3));
                            assertEquals("a\u03b2c", rows.getString(4));
                            count++;
                        }
                        assertEquals(mode == 0 ? 1 : 2, count);
                    }
                }
            }
        }
    }

    private static Object repeatedStreamParameters(final int kind) {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final Reader reader = new StringReader("a\u03b2c");
        return switch (kind) {
            case 0 -> Map.of("p", input, "r", reader);
            case 1 -> new StreamBean(input, reader);
            case 2 -> new StreamRecord(input, reader);
            default -> EntityId.of("p", input, "r", reader);
        };
    }

    @Test
    void deferredDriverReceivesIndependentCursorsAndSingleNamesRemainLazy() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final List<InputStream> bound = new ArrayList<>();
        doAnswer(call -> {
            bound.add(call.getArgument(1));
            return null;
        }).when(stmt).setBinaryStream(anyInt(), any(InputStream.class));
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final ByteArrayInputStream other = new ByteArrayInputStream(new byte[] { 9 });
        JdbcUtil.setParameters(ParsedSql.parse("select :p, :q, :p, :p, :q"), stmt, new Object[] { Map.of("p", input, "q", other) });
        assertEquals(5, bound.size());
        for (int i = 0; i < bound.size(); i++) {
            assertArrayEquals(i == 1 || i == 4 ? new byte[] { 9 } : new byte[] { 1, 2, 3 }, bound.get(i).readAllBytes());
        }
        bound.clear();
        final ByteArrayInputStream single = new ByteArrayInputStream(new byte[] { 4 });
        JdbcUtil.setParameters(ParsedSql.parse("select :p"), stmt, new Object[] { Map.of("p", single) });
        assertSame(single, bound.get(0));
        assertEquals(1, single.available());
    }

    @Test
    void aliasesUseIdentityAndLeaveUnsharedStreamsLazy() throws Exception {
        for (final boolean named : List.of(false, true)) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ParsedSql sql = ParsedSql.parse("select :a, :b, :scalar, :other, :b");
            final InputStream shared = new EqualStream(1);
            final InputStream single = new EqualStream(2);
            final Map<String, Object> parameters = Map.of("a", shared, "b", shared, "scalar", 42, "other", single);
            if (named) {
                try (NamedQuery query = new NamedQuery(stmt, sql)) {
                    query.setParameters(parameters);
                }
            } else {
                JdbcUtil.setParameters(sql, stmt, new Object[] { parameters });
            }

            final ArgumentCaptor<InputStream> contents = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt).setInt(3, 42);
            verify(stmt, times(4)).setBinaryStream(anyInt(), contents.capture());
            final List<InputStream> streams = contents.getAllValues();
            assertSame(single, streams.get(2));
            assertEquals(1, single.available());
            for (int i = 0; i < streams.size(); i++) {
                assertEquals(i == 2 ? 2 : 1, streams.get(i).read());
            }
        }
    }

    @Test
    void lateLookupFailureLeavesSharedSourcesUnread() throws Exception {
        final ParsedSql sql = ParsedSql.parse("select :a, :b, :last");
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final IllegalStateException expected = new IllegalStateException("last value unavailable");
        final Map<String, Object> values = new java.util.HashMap<>(Map.of("a", input, "b", input, "last", 3)) {
            @Override
            public Object get(final Object key) {
                if ("last".equals(key)) {
                    throw expected;
                }

                return super.get(key);
            }
        };

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, sql);
        assertSame(expected, assertThrows(IllegalStateException.class, () -> query.setParameters(values)));
        assertEquals(2, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(stmt).close();
    }

    @Test
    void closedStatementsRejectAliasedNamesWithoutReadingTheSource() throws Exception {
        final ParsedSql sql = ParsedSql.parse("select :a, :b");
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Map<String, InputStream> values = Map.of("a", input, "b", input);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.isClosed()).thenReturn(true);
        assertThrows(SQLException.class, () -> JdbcUtil.setParameters(sql, stmt, new Object[] { values }));

        final NamedQuery query = new NamedQuery(stmt, sql);
        query.close();
        assertThrows(IllegalStateException.class, () -> query.setParameters(values));
        assertEquals(2, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
    }

    @Test
    void unsupportedStatementStateCheckStillAllowsIndependentReplayCursors() throws Exception {
        final byte[] bytes = { 1, 2, 3 };
        for (final Throwable unsupported : List.of(new SQLFeatureNotSupportedException(), new UnsupportedOperationException(), new AbstractMethodError())) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.isClosed()).thenThrow(unsupported);

            JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", new ByteArrayInputStream(bytes)) });

            final ArgumentCaptor<InputStream> bound = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt, times(2)).setBinaryStream(anyInt(), bound.capture());
            assertArrayEquals(bytes, bound.getAllValues().get(0).readAllBytes());
            assertArrayEquals(bytes, bound.getAllValues().get(1).readAllBytes());
        }
    }

    @Test
    void validationAndClosedStatementDoNotConsumeStreams() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p, :missing"), stmt, new Object[] { Map.of("p", input) }));
        assertEquals(3, input.available());
        when(stmt.isClosed()).thenReturn(true);
        assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", input) }));
        assertEquals(3, input.available());
        final SQLException failure = new SQLException("connection lost");
        when(stmt.isClosed()).thenThrow(failure);
        assertSame(failure,
                assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", input) })));
        assertEquals(3, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
    }

    @Tag("integration")
    @Test
    void repeatedBeanGetterIsEvaluatedOnce() throws Exception {
        final CountingBean bean = new CountingBean();
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:raw_replay_getter")) {
            JdbcUtil.prepareStmt(conn, "select :p, :p", new Object[] { bean }).close();
            assertEquals(1, bean.calls);
        }
    }

    @Test
    void bufferingFailurePreservesCauseAndClosesOnlyTheStatement() throws Exception {
        final IOException cause = new IOException("unreadable payload");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw cause;
            }

            @Override
            public void close() {
                fail("caller owns the stream");
            }
        };
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(conn.prepareStatement("select ?, ?")).thenReturn(stmt);
        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.prepareStmt(conn, "select :p, :p", Map.of("p", input)));
        assertSame(cause, thrown.getCause());
        verify(stmt).close();
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(conn, never()).close();
    }

    @Test
    void customTypesReceiveTheOriginalStreamWithoutBuffering() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql sql = ParsedSql.parse("select :p, :p");
        try (EncodedInput input = new EncodedInput()) {
            JdbcUtil.setParameters(sql, stmt, new Object[] { Map.of("p", input) });
            verify(stmt).setString(1, "converted");
            verify(stmt).setString(2, "converted");
            assertEquals(2, input.bindings);
            assertEquals(1, input.read());
        }
    }

    private static final class EqualStream extends ByteArrayInputStream {
        EqualStream(final int value) {
            super(new byte[] { (byte) value });
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof EqualStream;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    public record StreamRecord(InputStream p, Reader r) {
    }

    public static class StreamBean {
        @com.landawn.abacus.annotation.Type("BinaryStream")
        private InputStream p;
        @com.landawn.abacus.annotation.Type("CharacterStream")
        private Reader r;

        public StreamBean() {
        }

        StreamBean(final InputStream p, final Reader r) {
            this.p = p;
            this.r = r;
        }

        public InputStream getP() {
            return p;
        }

        public void setP(final InputStream p) {
            this.p = p;
        }

        public Reader getR() {
            return r;
        }

        public void setR(final Reader r) {
            this.r = r;
        }
    }

    public static class CountingBean {
        private int calls;

        public InputStream getP() {
            calls++;
            return new ByteArrayInputStream(new byte[] { 1 });
        }

        public void setP(final InputStream p) {
        }
    }
}
