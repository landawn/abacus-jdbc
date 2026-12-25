package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import javax.xml.transform.Result;
import javax.xml.transform.Source;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Handler;
import com.landawn.abacus.jdbc.Jdbc.HandlerFactory;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.jdbc.Jdbc.RowConsumer;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple3;

public class JdbcD6ReviewFixesTest extends TestBase {

    @AfterEach
    void tearDownSpringAndHandlers() {
        new SpringApplicationContext().setApplicationContext(null);
        HandlerFactory.unregister(ShortCircuitHandler.class);
    }

    // ---- Helper beans & custom types ----

    public static class SimpleBean {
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

    public static class EntityWithBlob {
        @Id
        private long id;
        private Blob payload;
        @Type(clazz = BorrowedClobAsClobType.class)
        private Clob borrowed;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Blob getPayload() {
            return payload;
        }

        public void setPayload(final Blob payload) {
            this.payload = payload;
        }

        public Clob getBorrowed() {
            return borrowed;
        }

        public void setBorrowed(final Clob borrowed) {
            this.borrowed = borrowed;
        }
    }

    public static final class BorrowedClobAsClobType extends AbstractType<Clob> {
        public BorrowedClobAsClobType() {
            super("D6BorrowedClobAsClob");
        }

        @Override
        public Class<Clob> javaType() {
            return Clob.class;
        }

        @Override
        public Clob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final Clob value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Clob valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class Box<T> {
        private T item;

        public T getItem() {
            return item;
        }

        public void setItem(final T item) {
            this.item = item;
        }
    }

    public static class Attachment {
        private SQLXML xml;

        public SQLXML getXml() {
            return xml;
        }

        public void setXml(final SQLXML xml) {
            this.xml = xml;
        }
    }

    public static class GenericOwner {
        @Id
        private long id;
        private Box<Attachment> box;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Box<Attachment> getBox() {
            return box;
        }

        public void setBox(final Box<Attachment> box) {
            this.box = box;
        }
    }

    @Table(alias = "addr")
    public static class AliasedAddress {
        private Blob doc;

        public Blob getDoc() {
            return doc;
        }

        public void setDoc(final Blob doc) {
            this.doc = doc;
        }
    }

    public static class AliasedUser {
        @Id
        private long id;
        private AliasedAddress homeAddress;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public AliasedAddress getHomeAddress() {
            return homeAddress;
        }

        public void setHomeAddress(final AliasedAddress homeAddress) {
            this.homeAddress = homeAddress;
        }
    }

    public static class NestedDoc {
        @Type(name = "SQLXML", scope = Type.Scope.PERSISTENCE)
        private String xml;
        @Type(name = "Blob", scope = Type.Scope.PERSISTENCE)
        private String bad;
        @Type(clazz = BorrowedClobToStringType.class, scope = Type.Scope.PERSISTENCE)
        private String text;

        public String getXml() {
            return xml;
        }

        public void setXml(final String xml) {
            this.xml = xml;
        }

        public String getBad() {
            return bad;
        }

        public void setBad(final String bad) {
            this.bad = bad;
        }

        public String getText() {
            return text;
        }

        public void setText(final String text) {
            this.text = text;
        }
    }

    public static class OuterDoc {
        @Id
        private long id;
        private NestedDoc doc;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public NestedDoc getDoc() {
            return doc;
        }

        public void setDoc(final NestedDoc doc) {
            this.doc = doc;
        }
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    public static final class BorrowedClobToStringType extends AbstractType {
        public BorrowedClobToStringType() {
            super("D6BorrowedClobToString");
        }

        @Override
        public Class javaType() {
            return String.class;
        }

        @Override
        public Object get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final Object value) {
            return value == null ? null : value.toString();
        }

        @Override
        public Object valueOf(final String value) {
            return value;
        }
    }

    public static class InvalidMetadataBean {
        @Column("dup")
        private String first;
        @Column("dup")
        private String second;

        public String getFirst() {
            return first;
        }

        public void setFirst(final String first) {
            this.first = first;
        }

        public String getSecond() {
            return second;
        }

        public void setSecond(final String second) {
            this.second = second;
        }
    }

    public static class SqlXmlBean implements SQLXML {
        static final AtomicBoolean ANY_FREED = new AtomicBoolean();
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        @Override
        public void free() {
            ANY_FREED.set(true);
        }

        @Override
        public InputStream getBinaryStream() {
            return null;
        }

        @Override
        public OutputStream setBinaryStream() {
            return null;
        }

        @Override
        public Reader getCharacterStream() {
            return null;
        }

        @Override
        public Writer setCharacterStream() {
            return null;
        }

        @Override
        public String getString() {
            return null;
        }

        @Override
        public void setString(final String value) {
        }

        @Override
        public <T extends Source> T getSource(final Class<T> sourceClass) {
            return null;
        }

        @Override
        public <T extends Result> T setResult(final Class<T> resultClass) {
            return null;
        }
    }

    public static final class ShortCircuitHandler implements Handler<Object> {
    }

    interface SampleDao {
    }

    private static ResultSetMetaData metaData(final String... labels) throws SQLException {
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(md.getColumnLabel(i + 1)).thenReturn(labels[i]);
            when(md.getColumnName(i + 1)).thenReturn(labels[i]);
        }
        return md;
    }

    // ---- F175 ----

    @Test
    void resultExtractorToBiResultExtractorPreservesOwnershipAndShape() throws SQLException {
        assertSame(BiResultExtractor.TO_DATASET, ResultExtractor.TO_DATASET.toBiResultExtractor());
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.TO_DATASET.toBiResultExtractor(), false));
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toDataset(SimpleBean.class).toBiResultExtractor(), false));
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toList(Blob.class).toBiResultExtractor(), false));
        assertEquals(ResultShape.ROWS, ResultShape.forExtractor(ResultExtractor.toList(Object[].class).toBiResultExtractor(), false));

        final Blob blob = mock(Blob.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = metaData("b");
        when(rs.getMetaData()).thenReturn(md);
        when(rs.next()).thenReturn(true, false);
        when(rs.getBlob(1)).thenReturn(blob);
        final SQLException closeError = new SQLException("close failed");
        final ResultSet wrapped = ResultSetProxy.wrap(rs, true, () -> {
            throw closeError;
        });

        final SQLException thrown = assertThrows(SQLException.class,
                () -> JdbcUtil.extractAndCloseResultSet(wrapped, ResultExtractor.toList(Blob.class).toBiResultExtractor()));
        assertSame(closeError, thrown);
        verify(blob, times(1)).free();
    }

    @Test
    void adaptedArrayRowsReleaseSharedHandlesOnceIfCursorCloseFails() throws SQLException {
        // Generic object reads materialize blobs, but retain SQL arrays as live handles.
        final Array shared = mock(Array.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = metaData("first", "second");
        when(rs.getMetaData()).thenReturn(metadata);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(shared);
        final SQLException closeError = new SQLException("close failed");
        final ResultSet wrapped = ResultSetProxy.wrap(rs, true, () -> {
            verify(shared, never()).free();
            throw closeError;
        });

        final var extractor = ResultExtractor.toList(Object[].class).toBiResultExtractor();
        assertSame(closeError, assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(wrapped, extractor)));
        verify(shared).free();
    }

    // ---- F176 ----

    @Test
    void toMergedListPreservesGenericNestedBeanTypeInHandlePath() throws SQLException {
        final SQLXML first = mock(SQLXML.class);
        final SQLXML second = mock(SQLXML.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = metaData("id", "box.item.xml");
        when(rs.getMetaData()).thenReturn(md);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong(1)).thenReturn(1L, 1L);
        when(rs.getSQLXML(2)).thenReturn(first, second);

        final List<GenericOwner> merged = ResultExtractor.toMergedList(GenericOwner.class).apply(rs);
        assertEquals(1, merged.size());
        final SQLXML retained = merged.get(0).getBox().getItem().getXml();
        assertTrue(retained == first || retained == second);
        final SQLXML displaced = retained == first ? second : first;
        verify(retained, never()).free();
        verify(displaced, times(1)).free();
    }

    // ---- F177 ----

    @Test
    void rowExtractorResolvesTableAliasNestedDbType() throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = metaData("id", "addr.doc");
        when(rs.getMetaData()).thenReturn(md);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getBlob(2)).thenReturn(blob);

        final List<AliasedUser> merged = ResultExtractor.toMergedList(AliasedUser.class).apply(rs);
        assertEquals(1, merged.size());
        assertEquals(7L, merged.get(0).getId());
        assertSame(blob, merged.get(0).getHomeAddress().getDoc());
        verify(blob, never()).free();

        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getMetaData()).thenReturn(md);
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getLong(1)).thenReturn(7L);
        when(rs2.getBlob(2)).thenReturn(blob);
        final Dataset ds = ResultExtractor.toDataset(AliasedUser.class).apply(rs2);
        assertSame(blob, ds.get(0, 1));
    }

    // ---- F178 ----

    @Test
    void extractedMapRowsReleasesOwnedHandlesWhenSupplierReturnsNullOrFillThrows() throws SQLException {
        final RowExtractor extractor = RowExtractor.forType(EntityWithBlob.class);
        final List<String> labels = List.of("payload");

        final ResultSetMetaData mdPayload = metaData("payload");

        // 1. mapSupplier returns null
        final Blob blob1 = mock(Blob.class);
        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.getMetaData()).thenReturn(mdPayload);
        when(rs1.getBlob(1)).thenReturn(blob1);
        final BiRowMapper<Map<String, Object>> nullSupplierMapper = BiRowMapper.toMap(extractor, (k, v) -> true, size -> null);
        assertThrows(NullPointerException.class, () -> nullSupplierMapper.apply(rs1, labels));
        verify(blob1, times(1)).free();

        // 2. map.isEmpty() throws
        final Blob blob2 = mock(Blob.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getMetaData()).thenReturn(mdPayload);
        when(rs2.getBlob(1)).thenReturn(blob2);
        final IllegalStateException isEmptyFailure = new IllegalStateException("isEmpty failed");
        final Map<String, Object> brokenMap = new HashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isEmpty() {
                throw isEmptyFailure;
            }
        };
        final BiRowMapper<Map<String, Object>> brokenMapMapper = BiRowMapper.toMap(extractor, (k, v) -> true, size -> brokenMap);
        assertSame(isEmptyFailure, assertThrows(IllegalStateException.class, () -> brokenMapMapper.apply(rs2, labels)));
        verify(blob2, times(1)).free();

        // 3. non-RandomAccess columnLabels.iterator() throws
        final Blob blob3 = mock(Blob.class);
        final ResultSet rs3 = mock(ResultSet.class);
        when(rs3.getMetaData()).thenReturn(mdPayload);
        when(rs3.getBlob(1)).thenReturn(blob3);
        final IllegalStateException iterFailure = new IllegalStateException("iterator failed");
        final List<String> brokenLabels = new LinkedList<>(labels) {
            private static final long serialVersionUID = 1L;

            @Override
            public Iterator<String> iterator() {
                throw iterFailure;
            }
        };
        final BiRowMapper<Map<String, Object>> okMapMapper = BiRowMapper.toMap(extractor, (k, v) -> true, IntFunctions.ofMap());
        assertSame(iterFailure, assertThrows(IllegalStateException.class, () -> okMapMapper.apply(rs3, brokenLabels)));
        verify(blob3, times(1)).free();
    }

    // ---- F179 & F195 ----

    @Test
    void disposableObjArrayMapperReleasesOnlyFailingRowHandles() throws SQLException {
        final SQLXML row1Col1 = mock(SQLXML.class);
        final SQLXML row1Col2 = mock(SQLXML.class);
        final SQLXML row2Col1 = mock(SQLXML.class);
        final SQLException col2Failure = new SQLException("col 2 failed");

        final ResultSetMetaData md = metaData("c1", "c2");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        when(rs.getObject(1)).thenReturn(row1Col1, row2Col1);
        when(rs.getObject(2)).thenReturn(row1Col2).thenThrow(col2Failure);

        final RowMapper<DisposableObjArray> mapper = RowMapper.toDisposableObjArray();
        final DisposableObjArray first = mapper.apply(rs);
        assertSame(row1Col1, first.get(0));
        assertSame(row1Col2, first.get(1));

        assertSame(col2Failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(row2Col1, times(1)).free();
        verify(row1Col1, never()).free();
        verify(row1Col2, never()).free();
    }

    @Test
    void typedDisposableObjArrayMapperReleasesOwnedAndSparesBorrowedHandles() throws SQLException {
        final Blob row1Blob = mock(Blob.class);
        final Clob row1Borrowed = mock(Clob.class);
        final Blob row2Blob = mock(Blob.class);
        final SQLException col2Failure = new SQLException("row2 col2 failed");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getBlob(1)).thenReturn(row1Blob, row2Blob);
        when(rs.getClob(2)).thenReturn(row1Borrowed).thenThrow(col2Failure);

        final BiRowMapper<DisposableObjArray> mapper = BiRowMapper.toDisposableObjArray(EntityWithBlob.class);
        final List<String> labels = List.of("payload", "borrowed");
        final DisposableObjArray first = mapper.apply(rs, labels);
        assertSame(row1Blob, first.get(0));
        assertSame(row1Borrowed, first.get(1));

        assertSame(col2Failure, assertThrows(SQLException.class, () -> mapper.apply(rs, labels)));
        verify(row2Blob, times(1)).free();
        verify(row1Blob, never()).free();
        verify(row1Borrowed, never()).free();

        // Borrowed column in col 1 must NOT be freed when col 2 fails.
        final Clob borrowedCol1 = mock(Clob.class);
        final SQLException failPayload = new SQLException("payload fail");
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getClob(1)).thenReturn(borrowedCol1);
        when(rs2.getBlob(2)).thenThrow(failPayload);
        final BiRowMapper<DisposableObjArray> mapper2 = BiRowMapper.toDisposableObjArray(EntityWithBlob.class);
        assertSame(failPayload, assertThrows(SQLException.class, () -> mapper2.apply(rs2, List.of("borrowed", "payload"))));
        verify(borrowedCol1, never()).free();
    }

    @Test
    void disposableObjArrayConsumersReleasePartialRowHandlesOnReadFailureOnly() throws SQLException {
        final Array arr = mock(Array.class);
        final Blob blob = mock(Blob.class);
        final SQLException readFailure = new SQLException("read col 2 failed");
        final AtomicBoolean called = new AtomicBoolean();

        final ResultSetMetaData mdAB = metaData("a", "b");
        final ResultSetMetaData mdPayloadId = metaData("payload", "id");
        final ResultSetMetaData mdX = metaData("x");

        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.getMetaData()).thenReturn(mdAB);
        when(rs1.getObject(1)).thenReturn(arr);
        when(rs1.getObject(2)).thenThrow(readFailure);
        assertSame(readFailure, assertThrows(SQLException.class, () -> RowConsumer.forDisposableObjArray(row -> called.set(true)).accept(rs1)));
        assertFalse(called.get());
        verify(arr, times(1)).free();

        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getMetaData()).thenReturn(mdPayloadId);
        when(rs2.getBlob(1)).thenReturn(blob);
        when(rs2.getLong(2)).thenThrow(readFailure);
        assertSame(readFailure,
                assertThrows(SQLException.class, () -> RowConsumer.forDisposableObjArray(EntityWithBlob.class, row -> called.set(true)).accept(rs2)));
        assertFalse(called.get());
        verify(blob, times(1)).free();

        final SQLXML xml = mock(SQLXML.class);
        final ResultSet rs3 = mock(ResultSet.class);
        when(rs3.getObject(1)).thenReturn(xml);
        when(rs3.getObject(2)).thenThrow(readFailure);
        assertSame(readFailure,
                assertThrows(SQLException.class, () -> BiRowConsumer.forDisposableObjArray((labels, row) -> called.set(true)).accept(rs3, List.of("a", "b"))));
        assertFalse(called.get());
        verify(xml, times(1)).free();

        // Consumer throwing after successful read must NOT free observed handles.
        final SQLXML kept = mock(SQLXML.class);
        final ResultSet rs4 = mock(ResultSet.class);
        when(rs4.getMetaData()).thenReturn(mdX);
        when(rs4.getObject(1)).thenReturn(kept);
        final IllegalStateException consumerError = new IllegalStateException("consumer failed");
        assertSame(consumerError, assertThrows(IllegalStateException.class, () -> RowConsumer.forDisposableObjArray(row -> {
            throw consumerError;
        }).accept(rs4)));
        verify(kept, never()).free();
    }

    // ---- F180 & F184 ----

    @Test
    void biRowMapperToMapRowExtractorFollowsOwnedExtractorOwnership() throws SQLException {
        final BiRowMapper<Map<String, Object>> ownedMapper = BiRowMapper.toMap(RowExtractor.forType(EntityWithBlob.class));
        assertEquals(ResultShape.CELLS, ResultShape.forMapper(ownedMapper));
        assertEquals(ResultShape.ROWS, ResultShape.forExtractor(BiResultExtractor.toList(ownedMapper), false));

        final ResultSetMetaData mdPayload = metaData("payload");

        final Blob dupBlob = mock(Blob.class);
        final PreparedStatement psDup = mock(PreparedStatement.class);
        final ResultSet rsDup = mock(ResultSet.class);
        when(psDup.executeQuery()).thenReturn(rsDup);
        when(rsDup.getMetaData()).thenReturn(mdPayload);
        when(rsDup.next()).thenReturn(true, true);
        when(rsDup.getBlob(1)).thenReturn(dupBlob);
        final PreparedQuery queryDup = new PreparedQuery(psDup);
        assertThrows(DuplicateResultException.class, () -> queryDup.findOnlyOne(ownedMapper));
        verify(dupBlob, times(1)).free();

        final Blob closeBlob = mock(Blob.class);
        final PreparedStatement psClose = mock(PreparedStatement.class);
        final ResultSet rsClose = mock(ResultSet.class);
        when(psClose.executeQuery()).thenReturn(rsClose);
        when(rsClose.getMetaData()).thenReturn(mdPayload);
        when(rsClose.next()).thenReturn(true, false);
        when(rsClose.getBlob(1)).thenReturn(closeBlob);
        final IllegalStateException closeError = new IllegalStateException("close fail");
        final PreparedQuery queryClose = new PreparedQuery(psClose).onClose(() -> {
            throw closeError;
        });
        assertSame(closeError, assertThrows(IllegalStateException.class, () -> queryClose.list(ownedMapper)));
        verify(closeBlob, times(1)).free();

        // Custom (unowned) extractor stays ResultShape.OTHER and leaves handles untouched.
        final Blob borrowedBlob = mock(Blob.class);
        final RowExtractor custom = (rs, out) -> out[0] = borrowedBlob;
        final BiRowMapper<Map<String, Object>> customMapper = BiRowMapper.toMap(custom);
        assertEquals(ResultShape.OTHER, ResultShape.forMapper(customMapper));
        assertEquals(ResultShape.OTHER, ResultShape.forExtractor(BiResultExtractor.toList(customMapper), false));

        final PreparedStatement psCustom = mock(PreparedStatement.class);
        final ResultSet rsCustom = mock(ResultSet.class);
        when(psCustom.executeQuery()).thenReturn(rsCustom);
        when(rsCustom.getMetaData()).thenReturn(mdPayload);
        when(rsCustom.next()).thenReturn(true, true);
        assertThrows(DuplicateResultException.class, () -> new PreparedQuery(psCustom).findOnlyOne(customMapper));
        verify(borrowedBlob, never()).free();
    }

    // ---- F181 ----

    @Test
    void toListClassChecksRsNullAndSkipsMapperOnEmptyResultSet() throws SQLException {
        final IllegalArgumentException reNull = assertThrows(IllegalArgumentException.class,
                () -> ResultExtractor.toList(InvalidMetadataBean.class).apply(null));
        final IllegalArgumentException beNull = assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.toList(InvalidMetadataBean.class).apply(null, List.of("dup")));
        assertEquals(beNull.getMessage(), reNull.getMessage());

        final ResultSet empty = mock(ResultSet.class);
        when(empty.next()).thenReturn(false);
        assertEquals(List.of(), ResultExtractor.toList(InvalidMetadataBean.class).apply(empty));
        assertEquals(List.of(), BiResultExtractor.toList(InvalidMetadataBean.class).apply(empty, List.of("dup")));
    }

    // ---- F182 ----

    @Test
    void toMergedListCleanupFailurePreservesPrimaryAndSuppressesSecondary() throws SQLException {
        final SQLXML retained = mock(SQLXML.class);
        final SQLXML displaced = mock(SQLXML.class);
        final SQLException primary = new SQLException("displaced free failed");
        final SQLException secondary = new SQLException("retained free failed");
        doThrow(primary).when(displaced).free();
        doThrow(secondary).when(retained).free();

        final ResultSetMetaData md = metaData("id", "box.item.xml");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong(1)).thenReturn(1L, 1L);
        when(rs.getSQLXML(2)).thenReturn(retained, displaced);

        final SQLException thrown = assertThrows(SQLException.class, () -> ResultExtractor.toMergedList(GenericOwner.class).apply(rs));
        assertTrue(thrown == primary || thrown == secondary);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(thrown == primary ? secondary : primary, thrown.getSuppressed()[0]);
    }

    // ---- F183 ----

    @Test
    void resultSetLayoutBindIfSameLayoutClearsBoundRsOnReentrantMismatch() throws Exception {
        final Class<?> layoutClass = Class.forName("com.landawn.abacus.jdbc.Jdbc$ResultSetLayout");
        final Constructor<?> ctor = layoutClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        final Object layout = ctor.newInstance();

        final Method bind = layoutClass.getDeclaredMethod("bind", ResultSet.class, List.class);
        bind.setAccessible(true);
        final Method bindIfSame = layoutClass.getDeclaredMethod("bindIfSameLayout", ResultSet.class, List.class);
        bindIfSame.setAccessible(true);
        final Method isBoundTo = layoutClass.getDeclaredMethod("isBoundTo", ResultSet.class);
        isBoundTo.setAccessible(true);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSet rs3 = mock(ResultSet.class);
        bind.invoke(layout, rs1, List.of("a"));

        final List<String> reentrantLabels = new AbstractList<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public String get(final int index) {
                try {
                    bind.invoke(layout, rs3, List.of("b"));
                } catch (final Exception e) {
                    throw new AssertionError(e);
                }
                return "a";
            }
        };

        assertFalse((Boolean) bindIfSame.invoke(layout, rs2, reentrantLabels));
        assertFalse((Boolean) isBoundTo.invoke(layout, rs3));
    }

    // ---- F185 ----

    @Test
    void rowMapperBuilderMapReaderSnapshotsGettersBeforeMapSupplier() throws SQLException {
        final ResultSetMetaData mdOuter = metaData("c1", "c2", "c3");
        final ResultSet outer = mock(ResultSet.class);
        when(outer.getMetaData()).thenReturn(mdOuter);
        when(outer.getObject(1)).thenReturn("v1");
        when(outer.getObject(2)).thenReturn("v2");
        when(outer.getObject(3)).thenReturn("v3");

        final ResultSetMetaData mdInner = metaData("k");
        final ResultSet inner = mock(ResultSet.class);
        when(inner.getMetaData()).thenReturn(mdInner);
        when(inner.getObject(1)).thenReturn("iv");

        final AtomicBoolean reentered = new AtomicBoolean();
        final RowMapper<Map<String, Object>>[] holder = new RowMapper[1];
        holder[0] = RowMapper.builder().toMap(size -> {
            if (reentered.compareAndSet(false, true)) {
                try {
                    assertEquals(Map.of("k", "iv"), holder[0].apply(inner));
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            }
            return new HashMap<>(size);
        });

        assertEquals(Map.of("c1", "v1", "c2", "v2", "c3", "v3"), holder[0].apply(outer));
    }

    // ---- F186 ----

    @Test
    void biRowMapperNestedPropertiesFollowHandleOwnership() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        when(xml.getString()).thenReturn("<ok/>");
        final Clob borrowedClob = mock(Clob.class);
        when(borrowedClob.length()).thenReturn(5L);
        when(borrowedClob.getSubString(1, 5)).thenReturn("hello");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(10L);
        when(rs.getSQLXML(2)).thenReturn(xml);
        when(rs.getClob(3)).thenReturn(borrowedClob);

        final OuterDoc mapped = BiRowMapper.to(OuterDoc.class).apply(rs, List.of("id", "doc.xml", "doc.text"));
        assertEquals(10L, mapped.getId());
        assertEquals("<ok/>", mapped.getDoc().getXml());
        assertEquals("hello", mapped.getDoc().getText());
        verify(xml, times(1)).free();
        verify(borrowedClob, never()).free();

        // Failing conversion on nested @Type("Blob") String frees owned Blob.
        final Blob badBlob = mock(Blob.class);
        final ResultSet rsBad = mock(ResultSet.class);
        when(rsBad.getBlob(1)).thenReturn(badBlob);
        assertThrows(UnsupportedOperationException.class, () -> BiRowMapper.to(OuterDoc.class, Map.of("d", "doc")).apply(rsBad, List.of("d.bad")));
        verify(badBlob, times(1)).free();
    }

    // ---- F187 ----

    @Test
    @SuppressWarnings("unchecked")
    void biRowMapperBuilderListReleasesOwnedHandlesOnFinishCastFailure() throws SQLException {
        final Class<? extends List<?>> revClass = (Class<? extends List<?>>) ImmutableList.of(1).reversed().getClass();

        // All-owned standalone
        final Blob owned1 = mock(Blob.class);
        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.getBlob(1)).thenReturn(owned1);
        final BiRowMapper<? extends List<?>> ownedMapper = BiRowMapper.builder().get("b", ColumnGetter.GET_BLOB).to(revClass);
        assertThrows(ClassCastException.class, () -> ownedMapper.apply(rs1, List.of("b")));
        verify(owned1, times(1)).free();

        // Mixed standalone
        final Blob owned2 = mock(Blob.class);
        final Blob borrowed2 = mock(Blob.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getBlob(1)).thenReturn(owned2);
        final ColumnGetter<Blob> borrowedGetter = (rs, idx) -> borrowed2;
        final BiRowMapper<? extends List<?>> mixedMapper = BiRowMapper.builder().get("b", ColumnGetter.GET_BLOB).get("l", borrowedGetter).to(revClass);
        assertThrows(ClassCastException.class, () -> mixedMapper.apply(rs2, List.of("b", "l")));
        verify(owned2, times(1)).free();
        verify(borrowed2, never()).free();

        // Mixed via BiResultExtractor.toList
        final Blob owned3 = mock(Blob.class);
        final Blob borrowed3 = mock(Blob.class);
        final ResultSet rs3 = mock(ResultSet.class);
        when(rs3.next()).thenReturn(true, false);
        when(rs3.getBlob(1)).thenReturn(owned3);
        final ColumnGetter<Blob> borrowedGetter3 = (rs, idx) -> borrowed3;
        final BiRowMapper<? extends List<?>> mixedListMapper = BiRowMapper.builder().get("b", ColumnGetter.GET_BLOB).get("l", borrowedGetter3).to(revClass);
        assertThrows(ClassCastException.class, () -> BiResultExtractor.toList(mixedListMapper).apply(rs3, List.of("b", "l")));
        verify(owned3, times(1)).free();
        verify(borrowed3, never()).free();
    }

    // ---- F188 ----

    @Test
    void toListBeanTargetsAreUnowned() throws SQLException {
        assertEquals(ResultShape.OTHER, ResultShape.forExtractor(BiResultExtractor.toList(SimpleBean.class), false));
        assertEquals(ResultShape.OTHER, ResultShape.forExtractor(ResultExtractor.toList(SimpleBean.class), false));
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(BiResultExtractor.toList(Blob.class), false));
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toList(Blob.class), false));
        assertEquals(ResultShape.ROWS, ResultShape.forExtractor(BiResultExtractor.toList(Map.class), false));
        assertEquals(ResultShape.ROWS, ResultShape.forExtractor(ResultExtractor.toList(Map.class), false));

        SqlXmlBean.ANY_FREED.set(false);
        final ResultSetMetaData md = metaData("id");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn(99L);
        final SQLException closeError = new SQLException("close failed");
        final ResultSet wrapped = ResultSetProxy.wrap(rs, true, () -> {
            throw closeError;
        });

        // Even when rs.close() fails, a bean implementing SQLXML must not be freed by ResultCleanup.
        assertSame(closeError, assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(wrapped, BiResultExtractor.toList(SqlXmlBean.class))));
        assertFalse(SqlXmlBean.ANY_FREED.get());
    }

    // ---- F189 ----

    @Test
    void toEntityIdReleasesPartialFailureNullLabelAndDisplacedHandles() throws SQLException {
        // 1. SQLException on column 2 frees column 1.
        final SQLXML xml1 = mock(SQLXML.class);
        final SQLException readError = new SQLException("col 2 failed");
        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.getObject(1)).thenReturn(xml1);
        when(rs1.getObject(2)).thenThrow(readError);
        assertSame(readError, assertThrows(SQLException.class, () -> BiRowMapper.TO_ENTITY_ID.apply(rs1, List.of("a", "b"))));
        verify(xml1, times(1)).free();

        // 2. Null column label on column 2 frees both column 1 and pending column 2.
        final SQLXML xml2a = mock(SQLXML.class);
        final SQLXML xml2b = mock(SQLXML.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getObject(1)).thenReturn(xml2a);
        when(rs2.getObject(2)).thenReturn(xml2b);
        final List<String> nullLabel = new ArrayList<>();
        nullLabel.add("a");
        nullLabel.add(null);
        assertThrows(IllegalArgumentException.class, () -> BiRowMapper.TO_ENTITY_ID.apply(rs2, nullLabel));
        verify(xml2a, times(1)).free();
        verify(xml2b, times(1)).free();

        // 3. Repeated label frees displaced handle when absent from completed EntityId.
        final SQLXML displaced = mock(SQLXML.class);
        final SQLXML kept = mock(SQLXML.class);
        final ResultSet rs3 = mock(ResultSet.class);
        when(rs3.getObject(1)).thenReturn(displaced);
        when(rs3.getObject(2)).thenReturn(kept);
        final EntityId id3 = BiRowMapper.TO_ENTITY_ID.apply(rs3, List.of("a", "a"));
        assertSame(kept, id3.get("a"));
        verify(displaced, times(1)).free();
        verify(kept, never()).free();

        // 4. Repeated label retains handle if another column still holds it.
        final SQLXML shared = mock(SQLXML.class);
        final SQLXML replacement = mock(SQLXML.class);
        final ResultSet rs4 = mock(ResultSet.class);
        when(rs4.getObject(1)).thenReturn(shared);
        when(rs4.getObject(2)).thenReturn(shared);
        when(rs4.getObject(3)).thenReturn(replacement);
        final EntityId id4 = BiRowMapper.TO_ENTITY_ID.apply(rs4, List.of("a", "b", "a"));
        assertSame(replacement, id4.get("a"));
        assertSame(shared, id4.get("b"));
        verify(shared, never()).free();
        verify(replacement, never()).free();
    }

    // ---- F194 ----

    @Test
    void rowExtractorBuilderTracksHandleOwnershipPerColumn() throws SQLException {
        final RowExtractor ownedBuilder = RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build();
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toDataset(ownedBuilder), false));

        final ResultSetMetaData mdB = metaData("b");
        final ResultSetMetaData mdBC = metaData("b", "c");

        // 1. row 2 SQLException frees Blob from row 1
        final Blob b1 = mock(Blob.class);
        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.getMetaData()).thenReturn(mdB);
        when(rs1.next()).thenReturn(true).thenThrow(new SQLException("row 2 failed"));
        when(rs1.getBlob(1)).thenReturn(b1);
        assertThrows(SQLException.class, () -> JdbcUtil.extractData(rs1, 0, Integer.MAX_VALUE, ownedBuilder, true));
        verify(b1, times(1)).free();

        // 2. col 2 SQLException frees Blob from col 1
        final Blob b2 = mock(Blob.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getMetaData()).thenReturn(mdBC);
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getBlob(1)).thenReturn(b2);
        when(rs2.getObject(2)).thenThrow(new SQLException("col 2 failed"));
        assertThrows(SQLException.class,
                () -> JdbcUtil.extractData(rs2, 0, Integer.MAX_VALUE, RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build(), true));
        verify(b2, times(1)).free();

        // 3. rs.close() failure frees extracted Blob
        final Blob b3 = mock(Blob.class);
        final ResultSet rs3 = mock(ResultSet.class);
        when(rs3.getMetaData()).thenReturn(mdB);
        when(rs3.next()).thenReturn(true, false);
        when(rs3.getBlob(1)).thenReturn(b3);
        final SQLException closeError = new SQLException("close failed");
        final ResultSet wrappedRs3 = ResultSetProxy.wrap(rs3, true, () -> {
            throw closeError;
        });
        assertSame(closeError, assertThrows(SQLException.class,
                () -> JdbcUtil.extractData(wrappedRs3, 0, Integer.MAX_VALUE, RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build(), true)));
        verify(b3, times(1)).free();

        // 4. BiRowMapper.toMap rejects entry -> frees Blob
        final Blob b4 = mock(Blob.class);
        final ResultSet rs4 = mock(ResultSet.class);
        when(rs4.getMetaData()).thenReturn(mdB);
        when(rs4.getBlob(1)).thenReturn(b4);
        final BiRowMapper<Map<String, Object>> rejectMapper = BiRowMapper.toMap(RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build(), (k, v) -> false,
                IntFunctions.ofMap());
        assertEquals(Map.of(), rejectMapper.apply(rs4, List.of("b")));
        verify(b4, times(1)).free();

        // 5. A custom getter may share the row with built-in getters. Track its cells but protect the loan.
        final Blob borrowed = mock(Blob.class);
        final RowExtractor customBuilder = RowExtractor.builder().get(1, (rs, idx) -> borrowed).build();
        assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toDataset(customBuilder), false));
        final ResultSet rs5 = mock(ResultSet.class);
        when(rs5.getMetaData()).thenReturn(mdB);
        when(rs5.next()).thenReturn(true).thenThrow(new SQLException("fail"));
        assertThrows(SQLException.class, () -> JdbcUtil.extractData(rs5, 0, Integer.MAX_VALUE, customBuilder, true));
        verify(borrowed, never()).free();
    }

    // ---- F196 ----

    @Test
    void rowExtractorForTypeValidatesClassBeforeCopyingLabelsOrPrefixes() {
        final AtomicBoolean listTouched = new AtomicBoolean();
        final List<String> spyList = new ArrayList<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public <T> T[] toArray(final T[] a) {
                listTouched.set(true);
                throw new AssertionError("toArray should not be called");
            }
        };
        final AtomicBoolean armed = new AtomicBoolean();
        final AtomicBoolean mapTouched = new AtomicBoolean();
        final TreeMap<String, String> spyMap = new TreeMap<>((a, b) -> {
            if (armed.get()) {
                mapTouched.set(true);
                throw new AssertionError("comparator should not be called");
            }
            return a.compareTo(b);
        });
        spyMap.put("a", "b");
        armed.set(true);

        final IllegalArgumentException nullEx = assertThrows(IllegalArgumentException.class, () -> RowExtractor.forType(null, spyList, spyMap));
        assertNotNull(nullEx.getMessage());
        assertTrue(nullEx.getMessage().toLowerCase().contains("null"));
        assertFalse(listTouched.get());
        assertFalse(mapTouched.get());

        assertThrows(IllegalArgumentException.class, () -> RowExtractor.forType(String.class, spyList, spyMap));
        assertFalse(listTouched.get());
        assertFalse(mapTouched.get());
    }

    // ---- F197 ----

    @Test
    void handlerFactoryGetClassSkipsQualifierSpringLookupAfterConcurrentRegistration() {
        final String qualifier = ShortCircuitHandler.class.getCanonicalName();
        final ShortCircuitHandler registered = new ShortCircuitHandler();
        final AtomicInteger namedFactoryCalls = new AtomicInteger();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean(ShortCircuitHandler.class, () -> {
                assertTrue(HandlerFactory.register(registered));
                throw new IllegalStateException("typed lookup failed after registration");
            }, definition -> {
                definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE);
                definition.setPrimary(true);
            });
            context.registerBean(qualifier, ShortCircuitHandler.class, () -> {
                namedFactoryCalls.incrementAndGet();
                return new ShortCircuitHandler();
            }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
            context.refresh();

            assertSame(registered, HandlerFactory.get(ShortCircuitHandler.class));
            assertEquals(0, namedFactoryCalls.get());
        }
    }

    // ---- F198 ----

    @Test
    void pecsWildcardsAcceptSupertypeConsumersAndHandlers() throws SQLException {
        final AtomicInteger count = new AtomicInteger();
        final Consumer<Object> objConsumer = o -> count.incrementAndGet();
        final BiConsumer<Collection<String>, Object> biSuperConsumer = (c, o) -> count.incrementAndGet();

        final ResultSetMetaData md = metaData("id");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        when(rs.getObject(1)).thenReturn(1);
        when(rs.getLong(1)).thenReturn(1L);

        RowConsumer.forDisposableObjArray(objConsumer).accept(rs);
        RowConsumer.forDisposableObjArray(SimpleBean.class, objConsumer).accept(rs);
        BiRowConsumer.forDisposableObjArray(biSuperConsumer).accept(rs, List.of("id"));
        BiRowConsumer.forDisposableObjArray(SimpleBean.class, biSuperConsumer).accept(rs, List.of("id"));
        assertEquals(4, count.get());

        final Throwables.TriConsumer<Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException> before = (t, a, s) -> count
                .incrementAndGet();
        final Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException> after = (r, t, a,
                s) -> count.incrementAndGet();
        final Handler<SampleDao> h1 = HandlerFactory.createForBeforeInvoke(before);
        final Handler<SampleDao> h2 = HandlerFactory.createForAfterInvoke(after);
        final Handler<SampleDao> h3 = HandlerFactory.create(before, after);
        h1.beforeInvoke(null, new Object[0], null);
        h2.afterInvoke(null, null, new Object[0], null);
        h3.beforeInvoke(null, new Object[0], null);
        h3.afterInvoke(null, null, new Object[0], null);
        assertEquals(8, count.get());
    }
}
