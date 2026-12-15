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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockMakers;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.BinaryStreamType;
import com.landawn.abacus.type.CharacterStreamType;
import com.landawn.abacus.type.InputStreamType;
import com.landawn.abacus.type.ReaderType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.TypeFactory;

@Tag("2025")
class JdbcUtilStreamBindingTest {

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
}
