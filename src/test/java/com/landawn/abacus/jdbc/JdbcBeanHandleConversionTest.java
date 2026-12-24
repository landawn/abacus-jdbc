package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.u;

@Tag("base-test")
class JdbcBeanHandleConversionTest {
    public static final class Scalars {
        @Id
        public int line;
        public Integer boxed;
        public Long number;
        public StringBuilder text;
        public Byte[] boxedBytes;
        public String name;
        public List<Integer> numbers;
        public Set<Integer> distinct;
    }

    private static BatchProjection track(final Class<?> type) {
        final var info = ParserUtil.getBeanInfo(type);
        return new BatchProjection(null, info, new PropInfo[] { info.getPropInfo("line") }, new BatchProjection.Handles());
    }

    private static Jdbc.ColumnGetter<?> source(final Object handle, final boolean owned) {
        final Jdbc.ColumnGetter<?> getter = (rs, index) -> handle;
        return owned ? Jdbc.ColumnGetter.owned(getter) : getter;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void numericAndBuilderConversionsRespectOwnershipIncludingOnPrimitiveIds(final boolean owned) throws SQLException {
        for (final boolean capture : new boolean[] { false, true }) {
            for (final String column : List.of("line", "boxed", "number", "text")) {
                final Clob clob = mock(Clob.class);
                when(clob.length()).thenReturn(2L);
                when(clob.getSubString(1, 2)).thenReturn("42");
                final SQLXML xml = mock(SQLXML.class);
                when(xml.getString()).thenReturn("42");
                for (final Object locator : List.of(clob, xml)) {
                    final var mapper = Jdbc.BiRowMapper.builder().get(column, source(locator, owned)).to(Scalars.class);
                    final List<String> labels = column.equals("line") ? List.of("line") : List.of("line", column);
                    try (var scope = capture ? track(Scalars.class) : null) {
                        final Scalars row = mapper.apply(mock(ResultSet.class), labels);
                        final Object property = ParserUtil.getBeanInfo(Scalars.class).getPropInfo(column).getPropValue(row);
                        assertEquals("42", property.toString(), column);
                        if (capture && column.equals("line")) {
                            assertEquals(42, scope.idOf(row)[0]);
                        }
                    }
                }
                verify(clob, owned ? times(1) : never()).free();
                verify(xml, owned ? times(1) : never()).free();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void arrayToCollectionDoesNotLeaveTemporaryHandlesOnDeliveredRows(final boolean owned) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final java.sql.Array distinct = mock(java.sql.Array.class);
        when(array.getArray()).thenReturn(new Integer[] { 1, 2, 1 });
        when(distinct.getArray()).thenReturn(new Integer[] { 1, 2, 1 });
        final var mapper = Jdbc.BiRowMapper.builder().get("numbers", source(array, owned)).get("distinct", source(distinct, owned)).to(Scalars.class);
        try (var scope = track(Scalars.class);
             var handles = new BatchProjection.Handles()) {
            final Scalars row = mapper.apply(mock(ResultSet.class), List.of("line", "numbers", "distinct"));
            assertEquals(List.of(1, 2, 1), row.numbers);
            assertEquals(Set.of(1, 2), row.distinct);
            handles.capture(scope, List.of(row));
            handles.deliver(List.of(row));
        }
        verify(array, owned ? times(1) : never()).free();
        verify(distinct, owned ? times(1) : never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "name", "boxedBytes" })
    void unsupportedBlobConversionReleasesOnlyAnOwnedInput(final String column) throws SQLException {
        for (final boolean owned : new boolean[] { false, true }) {
            final Blob blob = mock(Blob.class);
            final var mapper = Jdbc.BiRowMapper.builder().get(column, source(blob, owned)).to(Scalars.class);
            assertThrows(UnsupportedOperationException.class, () -> mapper.apply(mock(ResultSet.class), List.of(column)));
            verify(blob, owned ? times(1) : never()).free();
        }
    }

    public record Wrapped(@Id int line, Optional<Blob> binary, u.Optional<Clob> text, Optional<SQLXML> xml, u.Nullable<java.sql.Array> numbers) {
    }

    @Test
    void defaultReadersOnlyTrackHoldersWhoseElementCanBeAHandle() {
        final var wrapped = ParserUtil.getBeanInfo(Wrapped.class);
        assertTrue(BatchProjection.mayReadHandles(wrapped));
        for (final String column : List.of("binary", "text", "xml", "numbers")) {
            assertTrue(BatchProjection.mayReadHandles(wrapped, List.of(column)), column);
            assertTrue(BatchProjection.ownsHandles(wrapped.getPropInfo(column)), column);
        }
        final var scalars = ParserUtil.getBeanInfo(Containers.class);
        assertFalse(BatchProjection.mayReadHandles(scalars, List.of("line", "content")));
        assertFalse(BatchProjection.ownsHandles(scalars.getPropInfo("content")));
    }

    public record Containers(@Id int line, SQLXML[] xmlArray, List<SQLXML> xmlList, Clob[] textArray, List<Clob> textList, List<Object> objects, Blob[] binary,
            List<java.sql.Array> arrays, Optional<Object> optional, Optional<String> content) {
    }

    @ParameterizedTest
    @ValueSource(strings = { "ordinary", "keep", "drop", "borrow" })
    void singletonContainersTransferTheirLocatorsButOptionalTextIsMaterialized(final String mode) throws SQLException {
        final boolean owned = !mode.equals("borrow");
        final SQLXML xmlArray = mock(SQLXML.class);
        final SQLXML xmlList = mock(SQLXML.class);
        final Clob textArray = mock(Clob.class);
        final Clob textList = mock(Clob.class);
        final Clob objects = mock(Clob.class);
        final Blob binary = mock(Blob.class);
        final java.sql.Array arrays = mock(java.sql.Array.class);
        final Clob optional = mock(Clob.class);
        final Clob content = mock(Clob.class);
        when(content.length()).thenReturn(2L);
        when(content.getSubString(1, 2)).thenReturn("42");
        final var mapper = Jdbc.BiRowMapper.builder()
                .get("xmlArray", source(xmlArray, owned))
                .get("xmlList", source(xmlList, owned))
                .get("textArray", source(textArray, owned))
                .get("textList", source(textList, owned))
                .get("objects", source(objects, owned))
                .get("binary", source(binary, owned))
                .get("arrays", source(arrays, owned))
                .get("optional", source(optional, owned))
                .get("content", source(content, owned))
                .to(Containers.class);
        final var labels = List.of("line", "xmlArray", "xmlList", "textArray", "textList", "objects", "binary", "arrays", "optional", "content");
        try (var scope = mode.equals("ordinary") ? null : track(Containers.class);
             var handles = new BatchProjection.Handles()) {
            final Containers row = mapper.apply(mock(ResultSet.class), labels);
            assertSame(xmlArray, row.xmlArray()[0]);
            assertSame(xmlList, row.xmlList().getFirst());
            assertSame(textArray, row.textArray()[0]);
            assertSame(textList, row.textList().getFirst());
            assertSame(objects, row.objects().getFirst());
            assertSame(binary, row.binary()[0]);
            assertSame(arrays, row.arrays().getFirst());
            assertSame(optional, row.optional().orElseThrow());
            assertEquals(Optional.of("42"), row.content());
            verify(content, owned ? times(1) : never()).free();
            verify(xmlArray, never()).free();
            verify(xmlList, never()).free();
            if (scope != null) {
                handles.capture(scope, List.of(row, row));
                handles.deliver(mode.equals("keep") ? List.of(row) : List.of());
            }
        }
        final var calls = mode.equals("drop") ? times(1) : never();
        verify(xmlArray, calls).free();
        verify(xmlList, calls).free();
        verify(textArray, calls).free();
        verify(textList, calls).free();
        verify(objects, calls).free();
        verify(binary, calls).free();
        verify(arrays, calls).free();
        verify(optional, calls).free();
        verify(content, owned ? times(1) : never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "keep", "drop", "borrow" })
    void holdersTransferTheActualLocatorToTheReturnedRow(final String mode) throws SQLException {
        final boolean owned = !mode.equals("borrow");
        final Blob binary = mock(Blob.class);
        final Clob text = mock(Clob.class);
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array numbers = mock(java.sql.Array.class);
        final var mapper = Jdbc.BiRowMapper.builder()
                .get("binary", source(binary, owned))
                .get("text", source(text, owned))
                .get("xml", source(xml, owned))
                .get("numbers", source(numbers, owned))
                .to(Wrapped.class);
        try (var scope = track(Wrapped.class);
             var handles = new BatchProjection.Handles()) {
            final Wrapped row = mapper.apply(mock(ResultSet.class), List.of("line", "binary", "text", "xml", "numbers"));
            assertSame(binary, row.binary().orElseThrow());
            assertSame(text, row.text().orElseNull());
            assertSame(xml, row.xml().orElseThrow());
            assertSame(numbers, row.numbers().orElseNull());
            // A duplicate forces retention checks even for the delivered row.
            handles.capture(scope, List.of(row, row));
            handles.deliver(mode.equals("keep") ? List.of(row) : List.of());
        }
        final var calls = mode.equals("drop") ? times(1) : never();
        verify(binary, calls).free();
        verify(text, calls).free();
        verify(xml, calls).free();
        verify(numbers, calls).free();
    }

    public record Streams(@Id int line, Reader reader, InputStream stream) {
    }

    public record Buffered(@Id int line, BufferedReader reader, BufferedInputStream stream) {
    }

    public record Unsupported(FileInputStream stream) {
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void discardedBufferedStreamsCloseEvenIfTheLocatorWasBorrowed(final boolean owned) throws Exception {
        final Clob text = mock(Clob.class);
        final Blob binary = mock(Blob.class);
        final Reader reader = mock(Reader.class);
        final InputStream stream = mock(InputStream.class);
        when(text.getCharacterStream()).thenReturn(reader);
        when(binary.getBinaryStream()).thenReturn(stream);
        final var mapper = Jdbc.BiRowMapper.builder().get("reader", source(text, owned)).get("stream", source(binary, owned)).to(Buffered.class);
        try (var scope = track(Buffered.class);
             var handles = new BatchProjection.Handles()) {
            final Buffered row = mapper.apply(mock(ResultSet.class), List.of("line", "reader", "stream"));
            verify(reader, never()).close();
            verify(stream, never()).close();
            handles.capture(scope, List.of(row));
            handles.deliver(List.of());
        }
        verify(reader).close();
        verify(stream).close();
        verify(text, owned ? times(1) : never()).free();
        verify(binary, owned ? times(1) : never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedStreamAdaptationClosesTheStreamAndOnlyAnOwnedLocator(final boolean owned) throws Exception {
        final Blob binary = mock(Blob.class);
        final InputStream stream = mock(InputStream.class);
        when(binary.getBinaryStream()).thenReturn(stream);
        final var mapper = Jdbc.BiRowMapper.builder().get("stream", source(binary, owned)).to(Unsupported.class);
        assertThrows(UnsupportedOperationException.class, () -> mapper.apply(mock(ResultSet.class), List.of("stream")));
        verify(stream).close();
        verify(binary, owned ? times(1) : never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "keep", "drop", "borrow" })
    void lobStreamsKeepTheirLocatorUntilCloseOrDiscard(final String mode) throws Exception {
        final boolean owned = !mode.equals("borrow");
        final Clob text = mock(Clob.class);
        final Blob binary = mock(Blob.class);
        when(text.getCharacterStream()).thenReturn(new StringReader("x"));
        when(binary.getBinaryStream()).thenReturn(new ByteArrayInputStream(new byte[] { 7 }));
        final var mapper = Jdbc.BiRowMapper.builder().get("reader", source(text, owned)).get("stream", source(binary, owned)).to(Streams.class);
        try (var scope = track(Streams.class);
             var handles = new BatchProjection.Handles()) {
            final Streams row = mapper.apply(mock(ResultSet.class), List.of("line", "reader", "stream"));
            handles.capture(scope, List.of(row, row));
            handles.deliver(mode.equals("drop") ? List.of() : List.of(row));
            if (!mode.equals("drop")) {
                verify(text, never()).free();
                verify(binary, never()).free();
                try (var reader = row.reader();
                     var stream = row.stream()) {
                    assertEquals('x', reader.read());
                    assertEquals(7, stream.read());
                }
            }
        }
        verify(text, owned ? times(1) : never()).free();
        verify(binary, owned ? times(1) : never()).free();
    }
}
