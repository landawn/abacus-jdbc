package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import javax.xml.transform.Result;
import javax.xml.transform.Source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.type.AbstractType;

/**
 * {@code RowExtractor.forType} only looks for lent JDBC handles in columns whose {@code Type} can return one. A custom
 * {@code Type} declared for {@code Object} or for an interface unrelated to JDBC still can, whereas an entity of plain
 * values needs no such search and its owned handles are released on failure.
 */
public class JdbcRowExtractorLentHandleTest extends TestBase {

    /** An application interface that says nothing about the handle its implementation also is. */
    public interface Document {
    }

    public interface ClobDocument extends Document, Clob {
    }

    public static final class LentDocumentType extends AbstractType<Document> {
        public LentDocumentType() {
            super("LentHandleDocument");
        }

        @Override
        public Class<Document> javaType() {
            return Document.class;
        }

        @Override
        public Document get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (Document) rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final Document value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Document valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    /** Like {@code oracle.sql.Datum}: no handle itself, but the superclass of one. */
    public abstract static class DocumentBase {
    }

    public abstract static class ClobDocumentBase extends DocumentBase implements Clob {
    }

    public static final class LentDocumentBaseType extends AbstractType<DocumentBase> {
        public LentDocumentBaseType() {
            super("LentHandleDocumentBase");
        }

        @Override
        public Class<DocumentBase> javaType() {
            return DocumentBase.class;
        }

        @Override
        public DocumentBase get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (DocumentBase) rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final DocumentBase value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DocumentBase valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class LentBaseClassRow {
        @Type(clazz = LentDocumentBaseType.class)
        private DocumentBase document;
        private String name;

        public DocumentBase getDocument() {
            return document;
        }

        public void setDocument(final DocumentBase document) {
            this.document = document;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static final class LentObjectType extends AbstractType<Object> {
        public LentObjectType() {
            super("LentHandleObject");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public Object get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final Object value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class LentRow {
        private Blob payload;
        @Type(clazz = LentDocumentType.class)
        private Document document;
        @Type(clazz = LentObjectType.class)
        private Object content;
        private String name;

        public Blob getPayload() {
            return payload;
        }

        public void setPayload(final Blob payload) {
            this.payload = payload;
        }

        public Document getDocument() {
            return document;
        }

        public void setDocument(final Document document) {
            this.document = document;
        }

        public Object getContent() {
            return content;
        }

        public void setContent(final Object content) {
            this.content = content;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private static ResultSet resultSet(final String... labels) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        when(rs.next()).thenReturn(true, true, false);
        return rs;
    }

    @Test
    void builderFreesRejectedAndPartiallyStoredHandlesButLeavesReusedSlotsAlone() throws SQLException {
        final ResultSet rs = resultSet("payload", "name");
        final Blob rejected = mock(Blob.class);
        final Blob partial = mock(Blob.class);
        final Blob stale = mock(Blob.class);
        final SQLException failure = new SQLException("second column");
        when(rs.getBlob(1)).thenReturn(rejected, partial);
        when(rs.getString(2)).thenThrow(failure);
        final RowExtractor extractor = RowExtractor.builder().get(1, Jdbc.ColumnGetter.GET_BLOB).getString(2).build();

        assertThrows(ArrayStoreException.class, () -> extractor.accept(rs, new String[2]));
        final Object[] buffer = { null, stale, stale };
        assertSame(failure, assertThrows(SQLException.class, () -> extractor.accept(rs, buffer)));
        verify(rejected).free();
        verify(partial).free();
        verify(stale, never()).free();
    }

    @Test
    void failedCloseAfterMixedExtractionProtectsTheBorrowedHandle() throws SQLException {
        final ResultSet rs = resultSet("payload", "loan");
        final Blob owned = mock(Blob.class);
        final Blob loan = mock(Blob.class);
        when(rs.getBlob(1)).thenReturn(owned);
        final AssertionError failure = new AssertionError("cursor close");
        doThrow(failure).when(rs).close();
        final RowExtractor extractor = RowExtractor.builder().get(1, Jdbc.ColumnGetter.GET_BLOB).get(2, (cursor, index) -> loan).build();

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(rs, 0, 1, extractor, true)));
        verify(owned).free();
        verify(loan, never()).free();
    }

    @Test
    void mixedBuilderReleasesOwnedHandlesOnceAcrossBufferedAndPartialRows() throws SQLException {
        final ResultSet rs = resultSet("payload", "loan", "name");
        final Blob owned = mock(Blob.class);
        final Blob loan = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getBlob(1)).thenReturn(owned);
        when(rs.getString(3)).thenReturn("a").thenThrow(failure);
        final RowExtractor extractor = RowExtractor.builder()
                .get(1, Jdbc.ColumnGetter.GET_BLOB)
                .get(2, (cursor, index) -> loan)
                .get(3, (cursor, index) -> cursor.getString(index))
                .build();

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs)));
        verify(owned).free();
        verify(loan, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void mixedBuilderProtectsLentIdentitiesWhenMapEntriesAreFiltered(final boolean shared) throws SQLException {
        final ResultSet rs = resultSet("payload", "loan");
        final Blob owned = mock(Blob.class);
        final Blob loan = shared ? owned : mock(Blob.class);
        when(rs.getBlob(1)).thenReturn(owned);
        final RowExtractor extractor = RowExtractor.builder().get(1, Jdbc.ColumnGetter.GET_BLOB).get(2, (cursor, index) -> loan).build();
        final var mapper = Jdbc.BiRowMapper.toMap(extractor, (key, value) -> false, java.util.HashMap::new);
        assertEquals(0, mapper.apply(rs, List.of("payload", "loan")).size());
        verify(loan, never()).free();
        if (!shared) {
            verify(owned).free();
        }
    }

    private static RowExtractor extractor(final boolean fixedLabels, final String... labels) {
        return fixedLabels ? RowExtractor.forType(LentRow.class, List.of(labels)) : RowExtractor.forType(LentRow.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedReadKeepsHandlesLentThroughBroadlyTypedColumns(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload", "document", "content", "name" };
        final ResultSet rs = resultSet(labels);
        final Blob owned = mock(Blob.class);
        final ClobDocument document = mock(ClobDocument.class);
        final Clob content = mock(Clob.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getBlob(1)).thenReturn(owned);
        when(rs.getClob(2)).thenReturn(document);
        when(rs.getClob(3)).thenReturn(content);
        when(rs.getString(4)).thenReturn("a").thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor(fixedLabels, labels)).apply(rs)));

        verify(owned).free();
        verify(document, never()).free();
        verify(content, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedReadKeepsAHandleLentThroughItsSuperclass(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "document", "name" };
        final ResultSet rs = resultSet(labels);
        final ClobDocumentBase document = mock(ClobDocumentBase.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getClob(1)).thenReturn(document);
        when(rs.getString(2)).thenReturn("a").thenThrow(failure);
        final RowExtractor extractor = fixedLabels ? RowExtractor.forType(LentBaseClassRow.class, List.of(labels))
                : RowExtractor.forType(LentBaseClassRow.class);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs)));

        verify(document, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedReadReleasesOwnedHandlesBesidePlainValues(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "name", "payload" };
        final ResultSet rs = resultSet(labels);
        final Blob first = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getString(1)).thenReturn("a", "b");
        when(rs.getBlob(2)).thenReturn(first).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor(fixedLabels, labels)).apply(rs)));

        verify(first).free();
    }

    /** A handle lent inside a holder, by a {@code Type} that is not the built-in one of that holder. */
    public static final class LentOptionalType extends AbstractType<Optional<Clob>> {
        public LentOptionalType() {
            super("LentHandleOptional");
        }

        @Override
        @SuppressWarnings({ "unchecked", "rawtypes" })
        public Class<Optional<Clob>> javaType() {
            return (Class) Optional.class;
        }

        @Override
        public Optional<Clob> get(final ResultSet rs, final int columnIndex) throws SQLException {
            return Optional.ofNullable(rs.getClob(columnIndex));
        }

        @Override
        public String stringOf(final Optional<Clob> value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Clob> valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    /** A final class is searched too if it is a handle itself. */
    public static final class LentXml implements SQLXML {
        private int freed;

        @Override
        public void free() {
            freed++;
        }

        @Override
        public InputStream getBinaryStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputStream setBinaryStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Reader getCharacterStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Writer setCharacterStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getString() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setString(final String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T extends Source> T getSource(final Class<T> sourceClass) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T extends Result> T setResult(final Class<T> resultClass) {
            throw new UnsupportedOperationException();
        }
    }

    public static final class LentXmlType extends AbstractType<LentXml> {
        public LentXmlType() {
            super("LentHandleXml");
        }

        @Override
        public Class<LentXml> javaType() {
            return LentXml.class;
        }

        @Override
        public LentXml get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (LentXml) rs.getSQLXML(columnIndex);
        }

        @Override
        public String stringOf(final LentXml value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LentXml valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class LentFinalClassRow {
        @Type(clazz = LentOptionalType.class)
        private Optional<Clob> optional;
        @Type(clazz = LentXmlType.class)
        private LentXml xml;
        private String name;

        public Optional<Clob> getOptional() {
            return optional;
        }

        public void setOptional(final Optional<Clob> optional) {
            this.optional = optional;
        }

        public LentXml getXml() {
            return xml;
        }

        public void setXml(final LentXml xml) {
            this.xml = xml;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void disposableRowFailureProtectsAnUnmappedColumnAlsoLentByAProperty(final boolean byLabel) throws SQLException {
        final List<String> labels = List.of("unmapped", "xml", "other", "name");
        final ResultSet rs = resultSet(labels.toArray(String[]::new));
        final LentXml loan = new LentXml();
        final SQLXML owned = mock(SQLXML.class);
        final SQLException failure = new SQLException("last column");
        when(rs.getObject(1)).thenReturn(loan);
        when(rs.getSQLXML(2)).thenReturn(loan);
        when(rs.getObject(3)).thenReturn(owned);
        when(rs.getString(4)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> {
            if (byLabel) {
                Jdbc.BiRowMapper.toDisposableObjArray(LentFinalClassRow.class).apply(rs, labels);
            } else {
                Jdbc.RowMapper.toDisposableObjArray(LentFinalClassRow.class).apply(rs);
            }
        }));
        assertEquals(0, loan.freed);
        verify(owned).free();
    }

    // Optional and LentXml are final, as String is, but their columns still can lend a handle.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedReadKeepsHandlesLentThroughAHolderOrAFinalHandleClass(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "optional", "xml", "name" };
        final ResultSet rs = resultSet(labels);
        final Clob clob = mock(Clob.class);
        final LentXml xml = new LentXml();
        final SQLException failure = new SQLException("second row");
        when(rs.getClob(1)).thenReturn(clob);
        when(rs.getSQLXML(2)).thenReturn(xml);
        when(rs.getString(3)).thenReturn("a").thenThrow(failure);
        final RowExtractor extractor = fixedLabels ? RowExtractor.forType(LentFinalClassRow.class, List.of(labels))
                : RowExtractor.forType(LentFinalClassRow.class);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs)));

        verify(clob, never()).free();
        assertEquals(0, xml.freed);
    }

    // The columns that may lend a handle are determined again with the column types of each layout, whether the previous
    // layout had none or had them at other positions.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anExtractorReusedForAnotherLayoutStillKeepsLentHandles(final boolean lentAtAnotherPosition) throws SQLException {
        final RowExtractor extractor = RowExtractor.forType(LentRow.class);
        final ResultSet previous = lentAtAnotherPosition ? resultSet("name", "content") : resultSet("name");
        when(previous.getString(1)).thenReturn("a");
        final Object[] row = new Object[lentAtAnotherPosition ? 2 : 1];
        extractor.accept(previous, row);
        assertEquals("a", row[0]);

        final ResultSet rs = resultSet("content", "payload");
        final Clob content = mock(Clob.class);
        when(rs.getClob(1)).thenReturn(content);
        when(rs.getBlob(2)).thenThrow(new SQLException("first row"));

        assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs));

        verify(content, never()).free();
    }

    // An application can call accept() itself. Nobody else then releases the handles of the columns read before the one that fails.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aDirectCallReleasesTheHandlesReadBeforeTheFailure(final boolean fixedLabels) throws SQLException {
        // Every column is a handle or a plain value; the unmapped label is read without a type.
        for (final String failing : new String[] { "name", "unmapped" }) {
            final String[] labels = { "payload", failing };
            final ResultSet rs = resultSet(labels);
            final Blob owned = mock(Blob.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getBlob(1)).thenReturn(owned);
            when(rs.getString(2)).thenThrow(failure);
            when(rs.getObject(2)).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> extractor(fixedLabels, labels).accept(rs, new Object[2])));

            verify(owned).free();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aDirectCallDeliversItsHandlesUnreleased(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload", "name" };
        final ResultSet rs = resultSet(labels);
        final Blob owned = mock(Blob.class);
        when(rs.getBlob(1)).thenReturn(owned);
        when(rs.getString(2)).thenReturn("a");
        final Object[] row = new Object[2];

        extractor(fixedLabels, labels).accept(rs, row);

        assertSame(owned, row[0]);
        assertEquals("a", row[1]);
        verify(owned, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void anArrayStoreFailureReleasesTheRejectedHandleAndKeepsUnwrittenSlots(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload" };
        final ResultSet rs = resultSet(labels);
        final Blob owned = mock(Blob.class);
        final Clob previous = mock(Clob.class);
        when(rs.getBlob(1)).thenReturn(owned);
        final Object[] row = new Clob[] { previous };

        assertThrows(ArrayStoreException.class, () -> extractor(fixedLabels, labels).accept(rs, row));

        assertSame(previous, row[0]);
        verify(previous, never()).free();
        verify(owned).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aCleanupFailureDoesNotReplaceTheArrayStoreFailure(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload" };
        final ResultSet rs = resultSet(labels);
        final Blob owned = mock(Blob.class);
        final SQLException cleanup = new SQLException("free");
        when(rs.getBlob(1)).thenReturn(owned);
        doThrow(cleanup).when(owned).free();

        final ArrayStoreException failure = assertThrows(ArrayStoreException.class, () -> extractor(fixedLabels, labels).accept(rs, new String[1]));

        assertEquals(1, failure.getSuppressed().length);
        assertSame(cleanup, failure.getSuppressed()[0]);
        verify(owned).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void anArrayStoreFailureReleasesEarlierHandlesButKeepsTheRejectedLoan(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload", "content" };
        final ResultSet rs = resultSet(labels);
        final Blob owned = mock(Blob.class);
        final Clob lent = mock(Clob.class);
        when(rs.getBlob(1)).thenReturn(owned);
        when(rs.getClob(2)).thenReturn(lent);

        assertThrows(ArrayStoreException.class, () -> extractor(fixedLabels, labels).accept(rs, new Blob[2]));

        verify(owned).free();
        verify(lent, never()).free();
    }

    // The reader and the collector must not both release the row that failed.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedDatasetReadReleasesEachHandleOnce(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "payload", "name" };
        final ResultSet rs = resultSet(labels);
        final Blob first = mock(Blob.class);
        final Blob second = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getBlob(1)).thenReturn(first, second);
        when(rs.getString(2)).thenReturn("a").thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor(fixedLabels, labels)).apply(rs)));

        verify(first).free();
        verify(second).free();
    }

    /** Neither {@code Number} nor {@code Timestamp} is final, so an application's subclass can be a handle as well. */
    public abstract static class BlobNumber extends Number implements Blob {
        private static final long serialVersionUID = 1L;
    }

    public abstract static class BlobTimestamp extends Timestamp implements Blob {
        private static final long serialVersionUID = 1L;

        BlobTimestamp() {
            super(0);
        }
    }

    public abstract static class LentValueType<T> extends AbstractType<T> {
        private final Class<T> javaType;

        LentValueType(final String name, final Class<T> javaType) {
            super(name);
            this.javaType = javaType;
        }

        @Override
        public Class<T> javaType() {
            return javaType;
        }

        @Override
        public T get(final ResultSet rs, final int columnIndex) throws SQLException {
            return javaType.cast(rs.getBlob(columnIndex));
        }

        @Override
        public String stringOf(final T value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public T valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static final class LentNumberType extends LentValueType<Number> {
        public LentNumberType() {
            super("LentHandleNumber", Number.class);
        }
    }

    public static final class LentTimestampType extends LentValueType<Timestamp> {
        public LentTimestampType() {
            super("LentHandleTimestamp", Timestamp.class);
        }
    }

    public static class LentValueRow {
        @Type(clazz = LentNumberType.class)
        private Number number;
        @Type(clazz = LentTimestampType.class)
        private Timestamp time;
        private BigDecimal amount;
        private Timestamp created;
        private String name;

        public Number getNumber() {
            return number;
        }

        public void setNumber(final Number number) {
            this.number = number;
        }

        public Timestamp getTime() {
            return time;
        }

        public void setTime(final Timestamp time) {
            this.time = time;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public void setAmount(final BigDecimal amount) {
            this.amount = amount;
        }

        public Timestamp getCreated() {
            return created;
        }

        public void setCreated(final Timestamp created) {
            this.created = created;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFailedReadKeepsAHandleLentAsANumberOrADate(final boolean fixedLabels) throws SQLException {
        final String[] labels = { "number", "time", "amount", "created", "name" };
        final ResultSet rs = resultSet(labels);
        final BlobNumber number = mock(BlobNumber.class);
        final BlobTimestamp time = mock(BlobTimestamp.class);
        final SQLException failure = new SQLException("second row");
        when(rs.getBlob(1)).thenReturn(number);
        when(rs.getBlob(2)).thenReturn(time);
        when(rs.getBigDecimal(3)).thenReturn(BigDecimal.ONE);
        when(rs.getTimestamp(4)).thenReturn(new Timestamp(1));
        when(rs.getString(5)).thenReturn("a").thenThrow(failure);
        final RowExtractor extractor = fixedLabels ? RowExtractor.forType(LentValueRow.class, List.of(labels)) : RowExtractor.forType(LentValueRow.class);

        assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs)));
        assertThrows(SQLException.class, () -> extractor.accept(rs, new Object[labels.length]));

        verify(number, never()).free();
        verify(time, never()).free();
    }
}
