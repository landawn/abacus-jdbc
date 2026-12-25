package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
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
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class JdbcBeanLobStreamsTest extends TestBase {

    public record BinaryValue(byte[] bytes) {
    }

    public record Streams(PushbackInputStream binary, DataInputStream data, FilterInputStream input, PushbackReader text, FilterReader reader) {
    }

    public record FileContent(FileReader file) {
    }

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

        final Streams row = builder.to(Streams.class).apply(rows, labels);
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

    public static final class RejectingBean {
        public DataInputStream getData() {
            return null;
        }

        public void setData(final DataInputStream data) {
            throw new IllegalArgumentException("the setter rejected the stream");
        }
    }

    @Test
    void failedPropertyAssignmentClosesTheUndeliveredStream() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        when(rows.getBlob(1)).thenReturn(blob);
        when(blob.getBinaryStream()).thenReturn(new ByteArrayInputStream(new byte[] { 7 }));
        final var mapper = Jdbc.BiRowMapper.builder().get("data", Jdbc.ColumnGetter.GET_BLOB).to(RejectingBean.class);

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
        final var mapper = Jdbc.BiRowMapper.builder().get("binary", (rs, i) -> binary).get("text", (rs, i) -> text).to(Streams.class);

        final Streams row = mapper.apply(mock(ResultSet.class), List.of("binary", "text"));
        assertNull(row.binary());
        assertNull(row.text());
        verify(binary).getBinaryStream();
        verify(text).getCharacterStream();
        verify(binary, never()).free();
        verify(text, never()).free();
    }
}
