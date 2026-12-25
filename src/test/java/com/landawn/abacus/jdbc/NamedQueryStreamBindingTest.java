package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.TypeReference;
import com.landawn.abacus.util.u;

@Tag("2025")
class NamedQueryStreamBindingTest extends NamedQueryBindingTestSupport {

    @Test
    void testSetAsciiStream() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream("test".getBytes());

        NamedQuery result = namedQuery.setAsciiStream(paramName, value);

        verify(mockPreparedStatement).setAsciiStream(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetAsciiStreamWithLength() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream("test".getBytes());
        long length = 4L;

        NamedQuery result = namedQuery.setAsciiStream(paramName, value, length);

        verify(mockPreparedStatement).setAsciiStream(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setAsciiStream_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setAsciiStream(parameter, value),
                (statement, index, value) -> statement.setAsciiStream(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setAsciiStreamLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setAsciiStream(parameter, value, (long) PAYLOAD.length()),
                (statement, index, value) -> statement.setAsciiStream(index, value, eq((long) PAYLOAD.length())));
    }

    @Test
    void testSetBinaryStream() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream(new byte[] { 1, 2, 3 });

        NamedQuery result = namedQuery.setBinaryStream(paramName, value);

        verify(mockPreparedStatement).setBinaryStream(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetBinaryStreamWithLength() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        long length = 3L;

        NamedQuery result = namedQuery.setBinaryStream(paramName, value, length);

        verify(mockPreparedStatement).setBinaryStream(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setBinaryStream_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setBinaryStream(parameter, value),
                (statement, index, value) -> statement.setBinaryStream(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setBinaryStreamLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setBinaryStream(parameter, value, (long) PAYLOAD.length()),
                (statement, index, value) -> statement.setBinaryStream(index, value, eq((long) PAYLOAD.length())));
    }

    @Test
    void testSetCharacterStream() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("test");

        NamedQuery result = namedQuery.setCharacterStream(paramName, value);

        verify(mockPreparedStatement).setCharacterStream(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetCharacterStreamWithLength() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("test");
        long length = 4L;

        NamedQuery result = namedQuery.setCharacterStream(paramName, value, length);

        verify(mockPreparedStatement).setCharacterStream(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setCharacterStream_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setCharacterStream(parameter, value),
                (statement, index, value) -> statement.setCharacterStream(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setCharacterStreamLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setCharacterStream(parameter, value, (long) READER_PAYLOAD.length()),
                (statement, index, value) -> statement.setCharacterStream(index, value, eq((long) READER_PAYLOAD.length())));
    }

    @Test
    void testSetNCharacterStream() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("unicode test");

        NamedQuery result = namedQuery.setNCharacterStream(paramName, value);

        verify(mockPreparedStatement).setNCharacterStream(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetNCharacterStreamWithLength() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("unicode test");
        long length = 12L;

        NamedQuery result = namedQuery.setNCharacterStream(paramName, value, length);

        verify(mockPreparedStatement).setNCharacterStream(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setNCharacterStream_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setNCharacterStream(parameter, value),
                (statement, index, value) -> statement.setNCharacterStream(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setNCharacterStreamLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setNCharacterStream(parameter, value, (long) READER_PAYLOAD.length()),
                (statement, index, value) -> statement.setNCharacterStream(index, value, eq((long) READER_PAYLOAD.length())));
    }

    @Test
    void testSetBlob() throws SQLException {
        String paramName = "param1";
        java.sql.Blob value = mock(java.sql.Blob.class);

        NamedQuery result = namedQuery.setBlob(paramName, value);

        verify(mockPreparedStatement).setBlob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetBlobInputStream() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream(new byte[] { 1, 2, 3 });

        NamedQuery result = namedQuery.setBlob(paramName, value);

        verify(mockPreparedStatement).setBlob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetBlobInputStreamWithLength() throws SQLException {
        String paramName = "param1";
        InputStream value = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        long length = 3L;

        NamedQuery result = namedQuery.setBlob(paramName, value, length);

        verify(mockPreparedStatement).setBlob(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setBlob_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final Blob blob = mock(Blob.class);
        assertNamedBinding(layout, (query, parameter) -> query.setBlob(parameter, blob), (statement, index) -> statement.setBlob(index, blob));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setBlobStream_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setBlob(parameter, value), (statement, index, value) -> statement.setBlob(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setBlobStreamLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, parameter, value) -> query.setBlob(parameter, value, (long) PAYLOAD.length()),
                (statement, index, value) -> statement.setBlob(index, value, eq((long) PAYLOAD.length())));
    }

    @Test
    void testSetClob() throws SQLException {
        String paramName = "param1";
        java.sql.Clob value = mock(java.sql.Clob.class);

        NamedQuery result = namedQuery.setClob(paramName, value);

        verify(mockPreparedStatement).setClob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetClobReader() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("test");

        NamedQuery result = namedQuery.setClob(paramName, value);

        verify(mockPreparedStatement).setClob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetClobReaderWithLength() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("test");
        long length = 4L;

        NamedQuery result = namedQuery.setClob(paramName, value, length);

        verify(mockPreparedStatement).setClob(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setClob_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final Clob clob = mock(Clob.class);
        assertNamedBinding(layout, (query, parameter) -> query.setClob(parameter, clob), (statement, index) -> statement.setClob(index, clob));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setClobReader_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setClob(parameter, value), (statement, index, value) -> statement.setClob(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setClobReaderLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setClob(parameter, value, (long) READER_PAYLOAD.length()),
                (statement, index, value) -> statement.setClob(index, value, eq((long) READER_PAYLOAD.length())));
    }

    @Test
    void testSetNClob() throws SQLException {
        String paramName = "param1";
        java.sql.NClob value = mock(java.sql.NClob.class);

        NamedQuery result = namedQuery.setNClob(paramName, value);

        verify(mockPreparedStatement).setNClob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetNClobReader() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("unicode test");

        NamedQuery result = namedQuery.setNClob(paramName, value);

        verify(mockPreparedStatement).setNClob(1, value);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetNClobReaderWithLength() throws SQLException {
        String paramName = "param1";
        Reader value = new StringReader("unicode test");
        long length = 12L;

        NamedQuery result = namedQuery.setNClob(paramName, value, length);

        verify(mockPreparedStatement).setNClob(1, value, length);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setNClob_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final NClob nclob = mock(NClob.class);
        assertNamedBinding(layout, (query, parameter) -> query.setNClob(parameter, nclob), (statement, index) -> statement.setNClob(index, nclob));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setNClobReader_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setNClob(parameter, value),
                (statement, index, value) -> statement.setNClob(index, value));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setNClobReaderLong_matchesNamedParameterPositions(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, parameter, value) -> query.setNClob(parameter, value, (long) READER_PAYLOAD.length()),
                (statement, index, value) -> statement.setNClob(index, value, eq((long) READER_PAYLOAD.length())));
    }

    // ============================================================================
    // Repeated stream buffering, length validation, and failure cleanup
    // ============================================================================

    @Test
    void negativeStreamLengthIsRejectedWithIllegalArgumentException() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :v"));

        assertThrows(IllegalArgumentException.class, () -> query.setBinaryStream("v", new ByteArrayInputStream(new byte[] { 1 }), -1));
        assertTrue(query.isClosed);
    }

    @Test
    void setParameters_mapLookupReplacesHeldReader_replaysTheFirstReaderForEveryOccurrence() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final List<String> bindings = new ArrayList<>();
        doAnswer(call -> {
            bindings.add(readString(call.getArgument(1, Reader.class)));
            return null;
        }).when(statement).setCharacterStream(anyInt(), any(Reader.class));

        final Holder<Reader> holder = Holder.of(new StringReader("first"));
        final Reader replacement = new StringReader("replacement");
        final Map<String, Object> row = new HashMap<>() {
            @Override
            public Object get(final Object key) {
                if ("title".equals(key)) {
                    holder.setValue(replacement);
                }
                return super.get(key);
            }
        };
        row.put("payload", holder);
        row.put("title", "text");

        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse("select :payload, :title, :payload"))) {
            query.setParameters(row);
        }

        assertEquals(List.of("first", "first"), bindings);
        assertEquals("replacement", readString(replacement));
    }

    @Test
    void repeatedValuesRemainIndependentWhenTheDriverReadsAfterBinding() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final List<InputStream> byteBindings = new ArrayList<>();
        final List<Reader> characterBindings = new ArrayList<>();
        doAnswer(call -> {
            byteBindings.add(call.getArgument(1));
            return null;
        }).when(statement).setBinaryStream(anyInt(), any(InputStream.class));
        doAnswer(call -> {
            characterBindings.add(call.getArgument(1));
            return null;
        }).when(statement).setCharacterStream(anyInt(), any(Reader.class));

        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)))) {
            query.setBinaryStream("payload", new ByteArrayInputStream(new byte[] { 1, 2, 3 }));
            query.setCharacterStream("payload", new StringReader("abc"));

            assertEquals(2, byteBindings.size());
            assertEquals(2, characterBindings.size());
            for (InputStream binding : byteBindings) {
                assertArrayEquals(new byte[] { 1, 2, 3 }, binding.readAllBytes());
            }
            for (Reader binding : characterBindings) {
                assertEquals("abc", readString(binding));
            }
        }
    }

    @Test
    void aSingleOccurrenceKeepsTheOriginalStreamsLazy() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final TrackingInputStream input = new TrackingInputStream("abc");
        final TrackingReader reader = new TrackingReader("abc");

        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(1)))) {
            query.setBinaryStream("payload", input);
            query.setCharacterStream("payload", reader);

            verify(statement).setBinaryStream(1, input);
            verify(statement).setCharacterStream(1, reader);
            assertEquals(3, input.available());
            assertEquals('a', reader.read());
        }
        assertFalse(input.closed);
        assertFalse(reader.closed);
    }

    @Test
    void bufferingFailureClosesTheQueryWithoutBindingPartialValues() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final IOException failure = new IOException("stream failed");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        };
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)));

        final SQLException thrown = assertThrows(SQLException.class, () -> query.setBinaryStream("payload", input));

        assertSame(failure, thrown.getCause());
        verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(statement).close();
    }

    @Test
    void readerFailureKeepsItsCauseWhenQueryCleanupAlsoFails() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final IOException readFailure = new IOException("reader failed");
        final IllegalStateException closeFailure = new IllegalStateException("close handler failed");
        final Reader reader = new Reader() {
            @Override
            public int read(final char[] chars, final int offset, final int length) throws IOException {
                throw readFailure;
            }

            @Override
            public void close() {
                throw new AssertionError("The caller owns the reader");
            }
        };
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2))).onClose(() -> {
            throw closeFailure;
        });

        final SQLException thrown = assertThrows(SQLException.class, () -> query.setCharacterStream("payload", reader));

        assertSame(readFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
        verify(statement, never()).setCharacterStream(anyInt(), any(Reader.class));
        verify(statement).close();
    }

    @Test
    void bufferingFailureWithAnUndeclaredCheckedExceptionClosesTheQuery() throws Exception {
        for (boolean characters : new boolean[] { false, true }) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final Exception failure = new Exception("undeclared checked failure");
            final InputStream input = new InputStream() {
                @Override
                public int read() {
                    throw NamedQueryStreamBindingTest.<RuntimeException> undeclared(failure);
                }
            };
            final Reader reader = new Reader() {
                @Override
                public int read(final char[] chars, final int offset, final int length) {
                    throw NamedQueryStreamBindingTest.<RuntimeException> undeclared(failure);
                }

                @Override
                public void close() {
                }
            };
            final NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)));

            final Throwable thrown = assertThrows(Throwable.class, () -> bindBytesOrCharacters(query, characters, input, reader));

            assertSame(failure, thrown);
            verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class), anyLong());
            verify(statement, never()).setCharacterStream(anyInt(), any(Reader.class), anyLong());
            verify(statement).close();
        }
    }

    @Test
    void invalidNamesAndLengthsAreRejectedBeforeReadingStreams() throws Exception {
        for (boolean invalidName : new boolean[] { false, true }) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final TrackingInputStream input = new TrackingInputStream("abc");
            final NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)));
            assertThrows(IllegalArgumentException.class, () -> query.setBinaryStream(invalidName ? "missing" : "payload", input, invalidName ? 3 : -1));
            assertEquals(3, input.available());
            assertFalse(input.closed);
            verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class), anyLong());
            verify(statement).close();
        }
    }

    @Test
    void aClosedQueryDoesNotConsumeRepeatedStreams() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final TrackingInputStream input = new TrackingInputStream("abc");
        final TrackingReader reader = new TrackingReader("abc");
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)));
        query.close();

        assertThrows(IllegalStateException.class, () -> query.setBinaryStream("payload", input));
        assertThrows(IllegalStateException.class, () -> query.setCharacterStream("payload", reader));
        assertEquals(3, input.available());
        assertEquals('a', reader.read());
        verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(statement, never()).setCharacterStream(anyInt(), any(Reader.class));
    }

    @Test
    void longLengthsAreNotNarrowedWhenDuplicatingStreams() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final long length = (long) Integer.MAX_VALUE + 1;
        final List<InputStream> byteBindings = new ArrayList<>();
        final List<Reader> characterBindings = new ArrayList<>();
        doAnswer(call -> {
            assertEquals(length, (long) call.getArgument(2));
            byteBindings.add(call.getArgument(1));
            return null;
        }).when(statement).setBinaryStream(anyInt(), any(InputStream.class), anyLong());
        doAnswer(call -> {
            assertEquals(length, (long) call.getArgument(2));
            characterBindings.add(call.getArgument(1));
            return null;
        }).when(statement).setCharacterStream(anyInt(), any(Reader.class), anyLong());

        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)))) {
            query.setBinaryStream("payload", new ByteArrayInputStream(new byte[] { 1, 2, 3 }), length);
            query.setCharacterStream("payload", new StringReader("abc"), length);
            assertEquals(2, byteBindings.size());
            assertEquals(2, characterBindings.size());
            for (InputStream binding : byteBindings) {
                assertArrayEquals(new byte[] { 1, 2, 3 }, binding.readAllBytes());
            }
            for (Reader binding : characterBindings) {
                assertEquals("abc", readString(binding));
            }
        }
    }

    @Test
    void zeroLengthAndNullStreamsDoNotConsumeAnyCallerData() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final TrackingInputStream input = new TrackingInputStream("abc");
        final TrackingReader reader = new TrackingReader("abc");
        doAnswer(call -> {
            final InputStream binding = call.getArgument(1);
            if (binding != null) {
                assertEquals(-1, binding.read());
            }
            return null;
        }).when(statement).setBinaryStream(anyInt(), any(), anyLong());
        doAnswer(call -> {
            final Reader binding = call.getArgument(1);
            if (binding != null) {
                assertEquals(-1, binding.read());
            }
            return null;
        }).when(statement).setCharacterStream(anyInt(), any(), anyLong());

        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse(repeatedSelect(2)))) {
            query.setBinaryStream("payload", input, 0);
            query.setCharacterStream("payload", reader, 0);
            query.setBinaryStream("payload", null, 0);
            query.setCharacterStream("payload", null, 0);
            assertEquals(3, input.available());
            assertEquals('a', reader.read());
            verify(statement).setBinaryStream(1, null, 0L);
            verify(statement).setBinaryStream(2, null, 0L);
            verify(statement).setCharacterStream(1, null, 0L);
            verify(statement).setCharacterStream(2, null, 0L);
        }
    }

    private static String repeatedSelect(final int occurrences) {
        return "select " + String.join(", ", java.util.Collections.nCopies(occurrences, ":payload"));
    }

    private static void bindBytesOrCharacters(final NamedQuery query, final boolean characters, final InputStream input, final Reader reader)
            throws SQLException {
        if (characters) {
            query.setCharacterStream("payload", reader, 3);
        } else {
            query.setBinaryStream("payload", input, 3);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E undeclared(final Throwable failure) throws E {
        throw (E) failure;
    }

    private static String readString(final Reader reader) throws IOException {
        final StringBuilder result = new StringBuilder();
        for (int ch; (ch = reader.read()) != -1;) {
            result.append((char) ch);
        }
        return result.toString();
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

    // ============================================================================
    // Holder-wrapped InputStream / Reader binding
    // ============================================================================

    @Test
    void holderWrappedStreams_repeatedAliasedAndDeduplicated() throws Exception {
        // 1) setObject(String, Optional<InputStream>) with repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<byte[]> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(inv.getArgument(1, InputStream.class).readAllBytes());
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final byte[] data = "hello-opt-stream".getBytes(StandardCharsets.UTF_8);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"))) {
                nq.setObject("p", Optional.of(new ByteArrayInputStream(data)));
            }
            assertEquals(2, captured.size());
            assertArrayEquals(data, captured.get(0));
            assertArrayEquals(data, captured.get(1));
        }

        // 2) setParameters(Map) with u.Optional<Reader> repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(readString(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :r, :r"))) {
                nq.setParameters(Map.of("r", u.Optional.of(new StringReader("hello-reader"))));
            }
            assertEquals(List.of("hello-reader", "hello-reader"), captured);
        }

        // 3) setParameters(bean) with repeated placeholders AND cross-property aliasing across all 5 holder shapes
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> capturedStrings = new LinkedHashMap<>();
            doAnswer(inv -> {
                final int idx = inv.getArgument(0);
                capturedStrings.put(idx, new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));
            doAnswer(inv -> {
                final int idx = inv.getArgument(0);
                capturedStrings.put(idx, readString(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            final InputStream sharedStream = new ByteArrayInputStream("shared-bytes".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(sharedStream));
            bean.setSecondOptStream(Optional.of(sharedStream));
            bean.setAbacusOptReader(u.Optional.of(new StringReader("abacus-opt")));
            bean.setNullableStream(u.Nullable.of(new ByteArrayInputStream("nullable-bytes".getBytes(StandardCharsets.UTF_8))));
            bean.setHolderReader(Holder.of(new StringReader("holder-reader")));
            bean.setOptObjStream(Optional.of(new ByteArrayInputStream("opt-obj-stream".getBytes(StandardCharsets.UTF_8))));

            final String sql = "SELECT :jdkOptStream, :jdkOptStream, :secondOptStream, "
                    + ":abacusOptReader, :abacusOptReader, :nullableStream, :nullableStream, " + ":holderReader, :holderReader, :optObjStream, :optObjStream";

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql))) {
                nq.setParameters(bean);
            }

            assertEquals("shared-bytes", capturedStrings.get(1));
            assertEquals("shared-bytes", capturedStrings.get(2));
            assertEquals("shared-bytes", capturedStrings.get(3));
            assertEquals("abacus-opt", capturedStrings.get(4));
            assertEquals("abacus-opt", capturedStrings.get(5));
            assertEquals("nullable-bytes", capturedStrings.get(6));
            assertEquals("nullable-bytes", capturedStrings.get(7));
            assertEquals("holder-reader", capturedStrings.get(8));
            assertEquals("holder-reader", capturedStrings.get(9));
            assertEquals("opt-obj-stream", capturedStrings.get(10));
            assertEquals("opt-obj-stream", capturedStrings.get(11));
        }

        // 4) setParameters(bean, parameterNames) deduplicates repeated holder-wrapped stream name via boundStreamNames
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final InputStream stream = new ByteArrayInputStream("once".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(stream));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :jdkOptStream"))) {
                nq.setParameters(bean, List.of("jdkOptStream", "jdkOptStream"));
            }

            verify(ps, times(1)).setBinaryStream(eq(1), any(InputStream.class));
        }
    }

    @Test
    void setObject_typedHolderStreamsRepeatedOptionalEmptyAndClosedStreamRejection() throws Exception {
        // 1) 3-arg setObject(String, Optional<InputStream>, Type) with repeated placeholders & single Holder<Reader>
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> capturedBytes = new ArrayList<>();
            doAnswer(inv -> {
                capturedBytes.add(new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream stream = new ByteArrayInputStream("typed-3arg-stream".getBytes(StandardCharsets.UTF_8));
            final Type<Optional<InputStream>> optStreamType = Type.of(new TypeReference<Optional<InputStream>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"))) {
                nq.setObject("p", Optional.of(stream), optStreamType);
            }
            assertEquals(List.of("typed-3arg-stream", "typed-3arg-stream"), capturedBytes);

            final PreparedStatement ps2 = mock(PreparedStatement.class);
            final Reader reader = new StringReader("typed-3arg-reader");
            final Type<Holder<Reader>> holderReaderType = Type.of(new TypeReference<Holder<Reader>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps2, ParsedSql.parse("SELECT :r"))) {
                nq.setObject("r", Holder.of(reader), holderReaderType);
            }
            verify(ps2).setCharacterStream(1, reader);
        }

        // 2) Repeated Optional.empty() via bindObject (both 2-arg and 3-arg typed overloads)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Type<Optional<String>> optStringType = Type.of(new TypeReference<Optional<String>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b, :b"))) {
                nq.setObject("a", Optional.empty());
                nq.setObject("b", Optional.<String> empty(), optStringType);
            }
            verify(ps).setObject(1, null);
            verify(ps).setObject(2, null);
            verify(ps).setString(3, null);
            verify(ps).setString(4, null);
        }

        // 3) Closed NamedQuery rejects before buffering/reading repeated stream
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            nq.close();

            final AtomicInteger readCalls = new AtomicInteger();
            final InputStream unreadStream = new InputStream() {
                @Override
                public int read() throws IOException {
                    readCalls.incrementAndGet();
                    return -1;
                }
            };

            assertThrows(IllegalStateException.class, () -> nq.setObject("p", Optional.of(unreadStream)));
            assertThrows(IllegalStateException.class, () -> nq.setObject("p", unreadStream));
            assertEquals(0, readCalls.get(), "closed NamedQuery must reject before reading repeated stream");
            verify(ps, never()).setBinaryStream(anyInt(), any());
        }
    }

    @Test
    void bindArgumentsAndSubsetSelection_holderWrappedStreamsAliasedAndSingleLazy() throws Exception {
        // 1) NamedQuery.bindArguments with aliased holder-wrapped streams across repeated placeholder and distinct names
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("nq-bindargs-aliased".getBytes(StandardCharsets.UTF_8));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b"))) {
                nq.bindArguments(new Object[] { Optional.of(shared), u.Nullable.of(shared) }, new int[] { 0, 1 }, new String[] { "a", "b" });
            }
            assertEquals(Map.of(1, "nq-bindargs-aliased", 2, "nq-bindargs-aliased", 3, "nq-bindargs-aliased"), captured);
        }

        // 2) NamedQuery.bindArguments with non-aliased holder-wrapped stream (passes original instance without buffering)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final InputStream singleStream = new ByteArrayInputStream("nq-bindargs-single".getBytes(StandardCharsets.UTF_8));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :b"))) {
                nq.bindArguments(new Object[] { Optional.of(singleStream), "plain" }, new int[] { 0, 1 }, new String[] { "a", "b" });
            }
            verify(ps).setBinaryStream(1, singleStream);
            verify(ps).setString(2, "plain");
        }

        // 3) NamedQuery.setParameters(Object, Collection<String>) with two distinct names aliasing same stream + repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("nq-subset-aliased".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :jdkOptStream, :jdkOptStream, :secondOptStream"))) {
                nq.setParameters(bean, List.of("jdkOptStream", "secondOptStream"));
            }
            assertEquals(Map.of(1, "nq-subset-aliased", 2, "nq-subset-aliased", 3, "nq-subset-aliased"), captured);
        }
    }

    public static class HolderStreamBean {
        private Optional<InputStream> jdkOptStream;
        private Optional<InputStream> secondOptStream;
        private u.Optional<Reader> abacusOptReader;
        private u.Nullable<InputStream> nullableStream;
        private Holder<Reader> holderReader;
        private Optional<Object> optObjStream;

        public Optional<InputStream> getJdkOptStream() {
            return jdkOptStream;
        }

        public void setJdkOptStream(final Optional<InputStream> jdkOptStream) {
            this.jdkOptStream = jdkOptStream;
        }

        public Optional<InputStream> getSecondOptStream() {
            return secondOptStream;
        }

        public void setSecondOptStream(final Optional<InputStream> secondOptStream) {
            this.secondOptStream = secondOptStream;
        }

        public u.Optional<Reader> getAbacusOptReader() {
            return abacusOptReader;
        }

        public void setAbacusOptReader(final u.Optional<Reader> abacusOptReader) {
            this.abacusOptReader = abacusOptReader;
        }

        public u.Nullable<InputStream> getNullableStream() {
            return nullableStream;
        }

        public void setNullableStream(final u.Nullable<InputStream> nullableStream) {
            this.nullableStream = nullableStream;
        }

        public Holder<Reader> getHolderReader() {
            return holderReader;
        }

        public void setHolderReader(final Holder<Reader> holderReader) {
            this.holderReader = holderReader;
        }

        public Optional<Object> getOptObjStream() {
            return optObjStream;
        }

        public void setOptObjStream(final Optional<Object> optObjStream) {
            this.optObjStream = optObjStream;
        }
    }
}
