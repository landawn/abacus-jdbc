package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.IntFunction;

import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialException;
import javax.xml.transform.Result;
import javax.xml.transform.Source;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.jdbc.Jdbc.RowConsumer;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.stream.Stream;

/**
 * Cohesive suite verifying JDBC LOB/Array/SQLXML handle ownership and release across {@link Jdbc}
 * mappers, extractors, collectors, merged lists, adapters, and nested page queries.
 */
class JdbcHandleOwnershipTest extends TestBase {

    // Shared fixture helpers

    private static ResultSetMetaData metaData(final String... labels) throws SQLException {
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(md.getColumnLabel(i + 1)).thenReturn(labels[i]);
            when(md.getColumnName(i + 1)).thenReturn(labels[i]);
        }
        return md;
    }

    private static ResultSet resultSetWithLabels(final String... labels) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = metaData(labels);
        when(rs.getMetaData()).thenReturn(md);
        return rs;
    }

    // ---- Shared bean, record, and custom Type fixtures ----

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

    public record Wrapped(@Id int line, Optional<Blob> binary, u.Optional<Clob> text, Optional<SQLXML> xml, u.Nullable<Array> numbers) {
    }

    public record Containers(@Id int line, SQLXML[] xmlArray, List<SQLXML> xmlList, Clob[] textArray, List<Clob> textList, List<Object> objects, Blob[] binary,
            List<Array> arrays, Optional<Object> optional, Optional<String> content) {
    }

    public record HandleStreams(@Id int line, Reader reader, InputStream stream) {
    }

    public record BufferedHandleStreams(@Id int line, BufferedReader reader, BufferedInputStream stream) {
    }

    public record UnsupportedFileStream(FileInputStream stream) {
    }

    public record Projection(String code, Detail detail) {
    }

    public record Detail(long id) {
    }

    public static final class PrefixedList extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        public PrefixedList() {
            add("prefix");
        }
    }

    public static final class OneHandleOnly extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean add(final Object value) {
            if (JdbcUtil.isResultHandle(value) && stream().anyMatch(JdbcUtil::isResultHandle)) {
                return false;
            }
            return super.add(value);
        }
    }

    public static class NamedItem {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class ContainerEntity {
        @Id
        public Long id;
        private Object stored;

        public void setPayload(final Object value) {
            stored = Map.of("parts", new Object[] { null, value });
        }

        public Object getPayload() {
            return stored;
        }
    }

    public static final class WriteOnlyContainerEntity extends ContainerEntity {
        @Override
        public Object getPayload() {
            throw new IllegalStateException("property cannot be read after assignment");
        }
    }

    public static final class CyclicContainerEntity extends ContainerEntity {
        @Override
        public void setPayload(final Object value) {
            final Holder<Object> cycle = Holder.of(value);
            cycle.setValue(cycle);
            super.setPayload(cycle);
        }
    }

    public static class MergeItem {
        @Id
        private Long id;
        private String name;
        private Array tags;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public Array getTags() {
            return tags;
        }

        public void setTags(final Array tags) {
            this.tags = tags;
        }
    }

    public static class MergeParent {
        @Id
        private Long id;
        private Array tags;
        private List<MergeChild> children;
        private MergeChild primary;

        public MergeChild getPrimary() {
            return primary;
        }

        public void setPrimary(final MergeChild primary) {
            this.primary = primary;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Array getTags() {
            return tags;
        }

        public void setTags(final Array tags) {
            this.tags = tags;
        }

        public List<MergeChild> getChildren() {
            return children;
        }

        public void setChildren(final List<MergeChild> children) {
            this.children = children;
        }
    }

    @Table(name = "child", alias = "ch")
    public static class MergeChild {
        @Id
        private Long id;
        private Array data;
        private List<MergeGrand> grands;

        public List<MergeGrand> getGrands() {
            return grands;
        }

        public void setGrands(final List<MergeGrand> grands) {
            this.grands = grands;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Array getData() {
            return data;
        }

        public void setData(final Array data) {
            this.data = data;
        }
    }

    @lombok.Data
    public static class MergeGrand {
        @Id
        private Long id;
        private Array data;
    }

    public static class OptionalMergeParent {
        @Id
        private Long id;
        private Optional<Array> tags;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Optional<Array> getTags() {
            return tags;
        }

        public void setTags(final Optional<Array> tags) {
            this.tags = tags;
        }
    }

    public static class WrappingMergeParent {
        @Id
        private Long id;
        private Optional<Object> storedTags;
        private int extraReads;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Object getTags() {
            return storedTags;
        }

        public void setTags(final Object value) {
            storedTags = Optional.ofNullable(value);
        }

        public String getExtra() {
            extraReads++;
            throw new IllegalStateException("not loaded");
        }

        public void setExtra(final String unused) {
            throw new IllegalStateException("not selected");
        }
    }

    public static class NestedHoldersMergeParent extends WrappingMergeParent {
        @Override
        public void setTags(final Object value) {
            super.setTags(Holder.of(u.Nullable.of(u.Optional.of(value))));
        }
    }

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

    public static final class LentXml implements SQLXML {
        int freed;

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

    public static final class BorrowedClobAsClobType extends AbstractType<Clob> {
        public BorrowedClobAsClobType() {
            super("OwnershipBorrowedClobAsClob");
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

    @SuppressWarnings({ "rawtypes", "unchecked" })
    public static final class BorrowedClobToStringType extends AbstractType {
        public BorrowedClobToStringType() {
            super("OwnershipBorrowedClobToString");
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

    // 1. Bean handle conversion & container/holder/stream ownership

    @Nested
    class BeanHandleConversionTests {
        private static BatchProjection track(final Class<?> type) {
            final var info = ParserUtil.getBeanInfo(type);
            return new BatchProjection(null, info, new PropInfo[] { info.getPropInfo("line") }, new BatchProjection.Handles());
        }

        private static ColumnGetter<?> source(final Object handle, final boolean owned) {
            final ColumnGetter<?> getter = (rs, index) -> handle;
            return owned ? ColumnGetter.owned(getter) : getter;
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
                        final var mapper = BiRowMapper.builder().get(column, source(locator, owned)).to(Scalars.class);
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
            final Array array = mock(Array.class);
            final Array distinct = mock(Array.class);
            when(array.getArray()).thenReturn(new Integer[] { 1, 2, 1 });
            when(distinct.getArray()).thenReturn(new Integer[] { 1, 2, 1 });
            final var mapper = BiRowMapper.builder().get("numbers", source(array, owned)).get("distinct", source(distinct, owned)).to(Scalars.class);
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
                final var mapper = BiRowMapper.builder().get(column, source(blob, owned)).to(Scalars.class);
                assertThrows(UnsupportedOperationException.class, () -> mapper.apply(mock(ResultSet.class), List.of(column)));
                verify(blob, owned ? times(1) : never()).free();
            }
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
            final Array arrays = mock(Array.class);
            final Clob optional = mock(Clob.class);
            final Clob content = mock(Clob.class);
            when(content.length()).thenReturn(2L);
            when(content.getSubString(1, 2)).thenReturn("42");
            final var mapper = BiRowMapper.builder()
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
            final Array numbers = mock(Array.class);
            final var mapper = BiRowMapper.builder()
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
                handles.capture(scope, List.of(row, row));
                handles.deliver(mode.equals("keep") ? List.of(row) : List.of());
            }
            final var calls = mode.equals("drop") ? times(1) : never();
            verify(binary, calls).free();
            verify(text, calls).free();
            verify(xml, calls).free();
            verify(numbers, calls).free();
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
            final var mapper = BiRowMapper.builder().get("reader", source(text, owned)).get("stream", source(binary, owned)).to(BufferedHandleStreams.class);
            try (var scope = track(BufferedHandleStreams.class);
                 var handles = new BatchProjection.Handles()) {
                final BufferedHandleStreams row = mapper.apply(mock(ResultSet.class), List.of("line", "reader", "stream"));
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
            final var mapper = BiRowMapper.builder().get("stream", source(binary, owned)).to(UnsupportedFileStream.class);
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
            final var mapper = BiRowMapper.builder().get("reader", source(text, owned)).get("stream", source(binary, owned)).to(HandleStreams.class);
            try (var scope = track(HandleStreams.class);
                 var handles = new BatchProjection.Handles()) {
                final HandleStreams row = mapper.apply(mock(ResultSet.class), List.of("line", "reader", "stream"));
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

    // 2. ColumnOne type mapper ownership

    @Nested
    class ColumnOneOwnershipTests {
        @Test
        void blobMapperListReleasesEarlierHandlesOnALaterFailure() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Blob first = mock(Blob.class);
            final SQLException failure = new SQLException("second row");
            when(rs.next()).thenReturn(true, true);
            when(rs.getBlob(1)).thenReturn(first).thenThrow(failure);

            final ResultExtractor<List<Blob>> extractor = ResultExtractor.toList(ColumnOne.get(Blob.class));

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(first).free();
        }

        @Test
        void clobMapperFilteredListReleasesEarlierHandlesOnALaterFailure() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Clob first = mock(Clob.class);
            final SQLException failure = new SQLException("cursor");
            when(rs.next()).thenReturn(true).thenThrow(failure);
            when(rs.getClob(1)).thenReturn(first);

            final ResultExtractor<List<Clob>> extractor = ResultExtractor.toList(cursor -> true, ColumnOne.get(Clob.class));

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(first).free();
        }

        @Test
        void objectMapperListReleasesARawArrayOnALaterFailure() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array first = mock(Array.class);
            final SQLException failure = new SQLException("second row");
            when(rs.next()).thenReturn(true, true);
            when(rs.getObject(1)).thenReturn(first).thenThrow(failure);

            final ResultExtractor<List<Object>> extractor = ResultExtractor.toList(ColumnOne.get(Object.class));

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(first).free();
            verify(rs, never()).getMetaData();
        }

        @Test
        void anExplicitHandlerRetainsItsHandleWhenTheCursorFails() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Blob borrowed = mock(Blob.class);
            when(rs.next()).thenReturn(true).thenThrow(new SQLException("cursor"));
            when(rs.getBlob(1)).thenReturn(borrowed);
            final var mapper = ColumnOne.get(com.landawn.abacus.type.Type.of(Blob.class));
            assertThrows(SQLException.class, () -> ResultExtractor.toList(mapper).apply(rs));
            verify(rs).getBlob(1);
            verify(borrowed, never()).free();
        }

        @Test
        void aSuccessfulListDeliversTheHandlesUnfreed() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Blob first = mock(Blob.class);
            final Blob second = mock(Blob.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getBlob(1)).thenReturn(first, second);

            assertEquals(List.of(first, second), ResultExtractor.toList(ColumnOne.get(Blob.class)).apply(rs));
            verify(first, never()).free();
            verify(second, never()).free();
        }

        @Test
        void repeatedLookupsShareTheMarkedMapperAndStandardTypesKeepTheirConstants() {
            final RowMapper<Blob> mapper = ColumnOne.get(Blob.class);

            assertSame(mapper, ColumnOne.get(Blob.class));
            assertSame(ColumnOne.GET_STRING, ColumnOne.get(String.class));
            assertSame(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toList(mapper), false));
        }
    }

    // 3. RowMapper / BiRowMapper getter-based handle release

    @Nested
    class RowMapperGetterOwnershipTests {
        private static ResultSet resultSetWithCount(final int columnCount) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData md = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(md);
            when(md.getColumnCount()).thenReturn(columnCount);
            return rs;
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "toCollection", "toMap", "toMapSupplier", "toFinisher", "toBiFinisher" })
        void aRowMapperBuilderRowThatCannotBeCompletedFreesItsHandles(final String terminal) throws SQLException {
            final ResultSet rs = resultSetWithLabels("id", "arr", "xml", "bad");
            final Array array = mock(Array.class);
            final SQLXML xml = mock(SQLXML.class);
            final SQLException failure = new SQLException("fourth column");
            when(rs.getInt(1)).thenReturn(1);
            when(rs.getObject(2)).thenReturn(array);
            when(rs.getObject(3)).thenReturn(xml);
            when(rs.getObject(4)).thenThrow(failure);

            final RowMapper.RowMapperBuilder builder = RowMapper.builder().getInt(1);
            final RowMapper<?> mapper = switch (terminal) {
                case "toArray" -> builder.toArray();
                case "toList" -> builder.toList();
                case "toCollection" -> builder.toCollection(ArrayList::new);
                case "toMap" -> builder.toMap();
                case "toMapSupplier" -> builder.toMap(IntFunctions.ofLinkedHashMap());
                case "toFinisher" -> builder.to(row -> row.copy());
                case "toBiFinisher" -> builder.to((labels, row) -> row.copy());
                default -> throw new AssertionError(terminal);
            };

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(array).free();
            verify(xml).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "array", "list", "map", "collection", "typedMap", "finisher" })
        @SuppressWarnings("deprecation")
        void failedRowsReleaseOnlyOwnedHandles(final String kind) throws SQLException {
            final ResultSet rs = resultSetWithLabels("owned", "lent", "bad");
            final Array owned = mock(Array.class);
            final SQLXML lent = mock(SQLXML.class);
            final SQLException failure = new SQLException("third column");
            when(rs.getObject(1)).thenReturn(owned);
            when(rs.getObject(3)).thenThrow(failure);

            final RowMapper.RowMapperBuilder builder = RowMapper.builder().get(2, (r, i) -> lent);
            final RowMapper<?> mapper = switch (kind) {
                case "array" -> builder.toArray();
                case "list" -> builder.toList();
                case "collection" -> builder.toCollection(ArrayList::new);
                case "map" -> builder.toMap();
                case "typedMap" -> BiRowMapper.builder().get("lent", (r, i) -> lent).to(Map.class).toRowMapper();
                default -> builder.to(row -> row.copy());
            };

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(owned).free();
            verify(lent, never()).free();
        }

        @Test
        void aBorrowedGetterDoesNotExposeTheSuppliersExistingHandlesOnFailure() throws SQLException {
            final ResultSet rs = resultSetWithLabels("borrowed", "bad");
            final Array supplied = mock(Array.class);
            final SQLXML lent = mock(SQLXML.class);
            final List<Object> row = new ArrayList<>(List.of(supplied));
            when(rs.getObject(2)).thenThrow(new SQLException("second column"));

            assertThrows(SQLException.class, () -> RowMapper.builder().get(1, (r, i) -> lent).toCollection(n -> row).apply(rs));
            verify(supplied, never()).free();
            verify(lent, never()).free();
        }

        @Test
        void aFinisherFailureLeavesTheValuesItSawToTheFinisher() throws SQLException {
            final ResultSet rs = resultSetWithLabels("arr");
            final Array array = mock(Array.class);
            when(rs.getObject(1)).thenReturn(array);
            final IllegalStateException failure = new IllegalStateException("finisher");

            final RowMapper<Object> mapper = RowMapper.builder().to(row -> {
                throw failure;
            });

            assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs)));
            verify(array, never()).free();
        }

        @Test
        void aRowMapperBuilderMapFreesAHandleDisplacedByARepeatedLabel() throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "a", "b");
            final Array displaced = mock(Array.class);
            final SQLXML kept = mock(SQLXML.class);
            when(rs.getObject(1)).thenReturn(displaced);
            when(rs.getObject(2)).thenReturn(kept);
            when(rs.getObject(3)).thenReturn(kept);

            final Map<String, Object> row = RowMapper.builder().toMap().apply(rs);

            assertEquals(Map.of("a", kept, "b", kept), row);
            verify(displaced).free();
            verify(kept, never()).free();
        }

        @Test
        void aPrePopulatedCollectionKeepsItsValuesWithTheSupplier() throws SQLException {
            final ResultSet rs = resultSetWithLabels("arr", "bad");
            final Array borrowed = mock(Array.class);
            final Array added = mock(Array.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getObject(1)).thenReturn(added);
            when(rs.getObject(2)).thenThrow(failure);

            final RowMapper<List<Object>> mapper = RowMapper.builder().toCollection(size -> {
                final List<Object> list = new ArrayList<>();
                list.add(borrowed);
                return list;
            });

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(borrowed, never()).free();
            verify(added, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "toCollection" })
        void aRowMapperGetterForAllRowThatCannotBeCompletedFreesItsHandles(final String factory) throws SQLException {
            final ResultSet rs = resultSetWithCount(3);
            final Array array = mock(Array.class);
            final SQLXML xml = mock(SQLXML.class);
            final SQLException failure = new SQLException("third column");
            when(rs.getObject(1)).thenReturn(array);
            when(rs.getObject(2)).thenReturn(xml);
            when(rs.getObject(3)).thenThrow(failure);

            final ColumnGetter<Object> getter = ColumnGetter.GET_OBJECT;
            final RowMapper<?> mapper = switch (factory) {
                case "toArray" -> RowMapper.toArray(getter);
                case "toList" -> RowMapper.toList(getter);
                case "toCollection" -> RowMapper.toCollection(getter, ArrayList::new);
                default -> throw new AssertionError(factory);
            };

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(array).free();
            verify(xml).free();
        }

        @Test
        void aRowMapperToCollectionPrePopulatedCollectionKeepsItsValuesWithTheSupplier() throws SQLException {
            final ResultSet rs = resultSetWithCount(2);
            final Array borrowed = mock(Array.class);
            final Array added = mock(Array.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getObject(1)).thenReturn(added);
            when(rs.getObject(2)).thenThrow(failure);

            final RowMapper<List<Object>> mapper = RowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> {
                final List<Object> list = new ArrayList<>();
                list.add(borrowed);
                return list;
            });

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(borrowed, never()).free();
            verify(added, never()).free();
        }

        @Test
        void rowMapperToArrayCompletedRowsKeepTheirHandles() throws SQLException {
            final ResultSet rs = resultSetWithCount(1);
            final Array array = mock(Array.class);
            when(rs.getObject(1)).thenReturn(array);

            RowMapper.toArray(ColumnGetter.GET_OBJECT).apply(rs);

            verify(array, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "toCollection" })
        void aBiRowMapperGetterRowThatCannotBeCompletedFreesItsHandles(final String factory) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array array = mock(Array.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getObject(1)).thenReturn(array);
            when(rs.getObject(2)).thenThrow(failure);

            final ColumnGetter<Object> getter = ColumnGetter.GET_OBJECT;
            final BiRowMapper<?> mapper = switch (factory) {
                case "toArray" -> BiRowMapper.toArray(getter);
                case "toList" -> BiRowMapper.toList(getter);
                case "toCollection" -> BiRowMapper.toCollection(getter, ArrayList::new);
                default -> throw new AssertionError(factory);
            };

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b"))));
            verify(array).free();
        }

        @ParameterizedTest
        @ValueSource(classes = { Object[].class, List.class, Map.class })
        void aBiRowMapperBuilderRowWithCustomGettersThatCannotBeCompletedFreesItsHandles(final Class<?> target) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array array = mock(Array.class);
            final SQLException failure = new SQLException("third column");
            when(rs.getInt(1)).thenReturn(1);
            when(rs.getObject(2)).thenReturn(array);
            when(rs.getObject(3)).thenThrow(failure);

            final BiRowMapper<?> mapper = BiRowMapper.builder().getInt("id").to(target);

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("id", "arr", "bad"))));
            verify(array).free();
        }

        @Test
        void aBiRowMapperBuilderMapWithCustomGettersFreesAHandleDisplacedByARepeatedLabel() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array displaced = mock(Array.class);
            when(rs.getInt(1)).thenReturn(1);
            when(rs.getObject(2)).thenReturn(displaced);
            when(rs.getObject(3)).thenReturn(3);

            final Map<?, ?> row = BiRowMapper.builder().getInt("id").to(Map.class).apply(rs, List.of("id", "a", "a"));

            assertEquals(Map.of("id", 1, "a", 3), row);
            verify(displaced).free();
        }

        @Test
        void anArrayStoreFailureFreesThePendingHandle() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array array = mock(Array.class);
            when(rs.getString(1)).thenReturn("x");
            when(rs.getArray(2)).thenReturn(array);

            final BiRowMapper<String[]> mapper = BiRowMapper.builder().get("b", ColumnGetter.owned(ResultSet::getArray)).to(String[].class);

            assertThrows(ArrayStoreException.class, () -> mapper.apply(rs, List.of("a", "b")));
            verify(array).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        @SuppressWarnings("rawtypes")
        void aDisplacedHandleCanStillBelongToAnotherRow(final boolean biMapper) throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "a");
            final Array earlier = mock(Array.class);
            final Array later = mock(Array.class);
            final Array discarded = mock(Array.class);
            when(rs.next()).thenReturn(true, true, true, false);
            when(rs.getObject(1)).thenReturn(later, earlier, discarded);
            when(rs.getObject(2)).thenReturn(earlier, "other", later);

            final List<? extends Map> rows = biMapper
                    ? BiResultExtractor.toList(BiRowMapper.builder(ColumnGetter.owned(ResultSet::getObject)).to(Map.class)).apply(rs, List.of("a", "a"))
                    : ResultExtractor.toList(RowMapper.builder().toMap()).apply(rs);

            assertSame(earlier, rows.get(0).get("a"));
            assertSame(later, rows.get(2).get("a"));
            verify(earlier, never()).free();
            verify(later, never()).free();
            verify(discarded).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "array", "builderArray", "builderMap", "builderList", "biArray", "biBuilderArray", "biBuilderMap", "biBuilderList" })
        void laterFailureReleasesCompletedAndPartialRowsOnce(final String kind) throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "b", "c");
            final Array shared = mock(Array.class);
            final SQLXML first = mock(SQLXML.class);
            final SQLException failure = new SQLException("second row");
            when(rs.next()).thenReturn(true, true);
            when(rs.getObject(1)).thenReturn(shared);
            when(rs.getObject(2)).thenReturn(first).thenThrow(failure);
            final ColumnGetter<Object> getter = ColumnGetter.owned(ResultSet::getObject);
            final var single = RowMapper.builder(getter);
            final var bi = BiRowMapper.builder(getter);
            final ResultExtractor<?> extractor = switch (kind) {
                case "array" -> ResultExtractor.toList(RowMapper.toArray(getter));
                case "builderArray" -> ResultExtractor.toList(single.toArray());
                case "builderMap" -> ResultExtractor.toList(single.toMap());
                case "builderList" -> ResultExtractor.toList(single.toList());
                default -> {
                    final BiRowMapper<?> mapper = switch (kind) {
                        case "biArray" -> BiRowMapper.toArray(getter);
                        case "biBuilderArray" -> bi.to(Object[].class);
                        case "biBuilderMap" -> bi.to(Map.class);
                        case "biBuilderList" -> bi.to(List.class);
                        default -> throw new AssertionError(kind);
                    };
                    yield r -> BiResultExtractor.toList(mapper).apply(r, List.of("a", "b", "c"));
                }
            };

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(first).free();
            verify(shared).free();
        }

        @Test
        void suppliedMapProtectsItsOverwrittenAndRetainedHandlesOnFailure() throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "b");
            final Array overwritten = mock(Array.class);
            final SQLXML retained = mock(SQLXML.class);
            final Map<String, Object> borrowed = new HashMap<>();
            borrowed.put("a", overwritten);
            final SQLException failure = new SQLException("cursor");
            when(rs.next()).thenReturn(true, true).thenThrow(failure);
            when(rs.getObject(1)).thenReturn(overwritten, "replacement");
            when(rs.getObject(2)).thenReturn(retained);
            final var maps = List.of(new HashMap<String, Object>(), borrowed).iterator();
            final var extractor = ResultExtractor.toList(RowMapper.builder().toMap(size -> maps.next()));

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(overwritten, never()).free();
            verify(retained, never()).free();
        }

        @Test
        void completedRowsKeepTheirHandles() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array array = mock(Array.class);
            when(rs.getObject(1)).thenReturn(array);

            final Object[] row = BiRowMapper.toArray(ColumnGetter.GET_OBJECT).apply(rs, List.of("a"));

            assertArrayEquals(new Object[] { array }, row);
            verify(array, never()).free();
        }
    }

    // 4. RowMapper <-> BiRowMapper adapter handle release

    @Nested
    @SuppressWarnings("deprecation")
    class RowMapperAdapterOwnershipTests {
        private PreparedStatement mockStmt;
        private ResultSet mockResultSet;
        private ResultSetMetaData mockMetaData;
        private PreparedQuery query;

        @BeforeEach
        void setUpQuery() throws SQLException {
            mockStmt = mock(PreparedStatement.class);
            mockResultSet = mock(ResultSet.class);
            mockMetaData = mock(ResultSetMetaData.class);
            when(mockStmt.executeQuery()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockStmt.getResultSet()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockResultSet.getMetaData()).thenReturn(mockMetaData, mockMetaData, mockMetaData);
            when(mockMetaData.getColumnCount()).thenReturn(1, 1, 1, 1, 1, 1);
            when(mockMetaData.getColumnLabel(1)).thenReturn("name", "name", "name", "name", "name");
            query = new PreparedQuery(mockStmt);
        }

        @AfterEach
        void closeQuery() {
            if (query != null) {
                query.close();
            }
        }

        @Test
        void toRowMapperOfToArrayReleasesCompletedRowsOnALaterFailure() throws SQLException {
            final Array first = mock(Array.class);
            final SQLException failure = new SQLException("second row");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> query.list(BiRowMapper.TO_ARRAY.toRowMapper())));
            verify(first).free();
        }

        @Test
        void toBiRowMapperOfAGetterListReleasesCompletedRowsOnALaterFailure() throws SQLException {
            final Blob first = mock(Blob.class);
            final SQLException failure = new SQLException("second row");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(first).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> query.list(RowMapper.toList(ColumnGetter.GET_BLOB).toBiRowMapper())));
            verify(first).free();
        }

        private static long freesAfterAFailedAdvance(final Throwables.Function<PreparedQuery, ?, SQLException> read) throws SQLException {
            final Blob blob = mock(Blob.class);
            final SQLException failure = new SQLException("advance");
            final ResultSetMetaData md = mock(ResultSetMetaData.class);
            when(md.getColumnCount()).thenReturn(1);
            when(md.getColumnLabel(1)).thenReturn("data");
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(md);
            when(rs.next()).thenReturn(true).thenThrow(failure);
            when(rs.getBlob(1)).thenReturn(blob);
            when(rs.getObject(1)).thenReturn(blob);
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.executeQuery()).thenReturn(rs);

            final Exception thrown = assertThrows(Exception.class, () -> read.apply(new PreparedQuery(stmt)));
            assertSame(failure, thrown instanceof SQLException ? thrown : thrown.getCause());
            return mockingDetails(blob).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().equals("free")).count();
        }

        private static Object readRows(final PreparedQuery read, final String mode, final RowMapper<?> mapper) throws SQLException {
            return switch (mode) {
                case "findOnlyOne" -> read.findOnlyOne(mapper);
                case "list" -> read.list(mapper);
                default -> {
                    try (Stream<?> rows = read.stream(mapper)) {
                        yield rows.toList();
                    }
                }
            };
        }

        private static Object readRows(final PreparedQuery read, final String mode, final BiRowMapper<?> mapper) throws SQLException {
            return switch (mode) {
                case "findOnlyOne" -> read.findOnlyOne(mapper);
                case "list" -> read.list(mapper);
                default -> {
                    try (Stream<?> rows = read.stream(mapper)) {
                        yield rows.toList();
                    }
                }
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "findOnlyOne", "list", "stream" })
        void toBiRowMapperOfAnOwnedColumnMapperReleasesLikeTheOriginal(final String mode) throws SQLException {
            final long original = freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB));
            if (!mode.equals("stream")) {
                assertEquals(1, original);
            }
            assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB.toBiRowMapper())));
            assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.<Blob> get(Blob.class).toBiRowMapper())));
        }

        @ParameterizedTest
        @ValueSource(strings = { "findOnlyOne", "list", "stream" })
        void toRowMapperOfASingleColumnBiRowMapperReleasesLikeTheOriginal(final String mode) throws SQLException {
            final long original = freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.to(Blob.class)));
            if (!mode.equals("stream")) {
                assertEquals(1, original);
            }
            assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.to(Blob.class).toRowMapper())));
            assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.builder().to(Blob.class).toRowMapper())));
            assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB.toBiRowMapper().toRowMapper())));
        }

        @Test
        void adaptersOfAnExplicitTypeMapperDoNotTakeTheHandle() throws SQLException {
            final RowMapper<Blob> lent = ColumnOne.get(com.landawn.abacus.type.Type.<Blob> of(Blob.class));
            assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent)));
            assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent.toBiRowMapper())));
            assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent.toBiRowMapper().toRowMapper())));
        }

        @Test
        void toRowMapperOfAMixedScalarMapperKeepsBorrowedHandlesOnALaterFailure() throws SQLException {
            final Blob lent = mock(Blob.class);
            final SQLException failure = new SQLException("advance");
            when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
            when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
            final BiRowMapper<Blob> mixed = BiRowMapper.builder().get("name", (rs, columnIndex) -> lent).to(Blob.class);

            assertSame(failure, assertThrows(SQLException.class, () -> query.list(mixed.toRowMapper())));
            verify(lent, never()).free();
        }
    }

    // 5. Declined collection handle ownership

    @Nested
    class DeclinedCollectionOwnershipTests {
        private static ResultSet resultSet(final int columnCount) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData md = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(md);
            when(md.getColumnCount()).thenReturn(columnCount);
            return rs;
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aConstructorPrefixDoesNotHideOwnedHandlesOnFailure(final boolean laterRow) throws SQLException {
            final ResultSet rs = resultSet(2);
            final Array handle = mock(Array.class);
            when(rs.getObject(1)).thenReturn(handle);
            when(rs.next()).thenReturn(true).thenThrow(new SQLException("cursor"));
            if (!laterRow) {
                when(rs.getObject(2)).thenThrow(new SQLException("column"));
            }

            final BiRowMapper<PrefixedList> mapper = BiRowMapper.to(PrefixedList.class);
            final SQLException failure = assertThrows(SQLException.class, () -> BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b")));
            assertEquals(laterRow ? "cursor" : "column", failure.getMessage());
            verify(handle).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aClassMappedListReleasesOnlyTheHandlesNoRowAccepted(final boolean filtered) throws SQLException {
            final ResultSet rs = resultSet(3);
            final Array first = mock(Array.class);
            final Array next = mock(Array.class);
            final Array dropped = mock(Array.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(first, next);
            when(rs.getObject(2)).thenReturn("text");
            when(rs.getObject(3)).thenReturn(next, dropped);
            final BiRowMapper<OneHandleOnly> mapper = filtered ? BiRowMapper.to(OneHandleOnly.class, name -> !"skip".equals(name), null)
                    : BiRowMapper.to(OneHandleOnly.class);

            final List<OneHandleOnly> rows = BiResultExtractor.toList(mapper).apply(rs, List.of("a", "skip", "b"));
            assertEquals(filtered ? List.of(List.of(first), List.of(next)) : List.of(List.of(first, "text"), List.of(next, "text")), rows);
            verify(first, never()).free();
            verify(next, never()).free();
            verify(dropped).free();
        }

        private static <C extends Collection<?>> Collection<?> map(final String factory, final ResultSet rs, final IntFunction<C> supplier)
                throws SQLException {
            return switch (factory) {
                case "RowMapper" -> RowMapper.toCollection(ColumnGetter.GET_OBJECT, supplier).apply(rs);
                case "BiRowMapper" -> BiRowMapper.toCollection(ColumnGetter.GET_OBJECT, supplier).apply(rs, List.of("a", "b", "c"));
                case "builder" -> RowMapper.builder().toCollection(supplier).apply(rs);
                default -> throw new AssertionError(factory);
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "RowMapper", "BiRowMapper", "builder" })
        void aDeclinedHandleIsFreed(final String factory) throws SQLException {
            final ResultSet rs = resultSet(3);
            final Array kept = mock(Array.class);
            final Array declined = mock(Array.class);
            when(rs.getObject(1)).thenReturn(kept);
            when(rs.getObject(2)).thenReturn(declined);
            when(rs.getObject(3)).thenReturn(3);

            final Collection<?> row = map(factory, rs, size -> new OneHandleOnly());

            assertEquals(List.of(kept, 3), row);
            verify(declined).free();
            verify(kept, never()).free();
        }

        @Test
        void anEqualButDistinctSerialBlobDeclinedByASetIsFreed() throws SQLException {
            final ResultSet rs = resultSet(2);
            final SerialBlob first = new SerialBlob(new byte[] { 1, 2 });
            final SerialBlob second = new SerialBlob(new byte[] { 1, 2 });
            assertEquals(first, second);
            when(rs.getObject(1)).thenReturn(first);
            when(rs.getObject(2)).thenReturn(second);

            final ColumnGetter<Object> lob = ColumnGetter.owned(ResultSet::getObject);
            final Set<Object> row = RowMapper.toCollection(lob, size -> new HashSet<Object>()).apply(rs);

            assertEquals(1, row.size());
            assertSame(first, row.iterator().next());
            assertEquals(2, first.length());
            assertThrows(SerialException.class, second::length);
        }

        @Test
        void aFailedReadReleasesDeclinedAndCompletedHandlesOnceAndProtectsSuppliedCollections() throws SQLException {
            final ResultSet rs = resultSet(2);
            final Array borrowed = mock(Array.class);
            final Array kept = mock(Array.class);
            final Array dropped = mock(Array.class);
            final SQLException failure = new SQLException("cursor");
            when(rs.next()).thenReturn(true, true, true).thenThrow(failure);
            when(rs.getObject(1)).thenReturn(kept, kept, borrowed);
            when(rs.getObject(2)).thenReturn(borrowed, dropped, dropped);
            final OneHandleOnly supplied = new OneHandleOnly();
            supplied.add(borrowed);
            final List<OneHandleOnly> rows = List.of(new OneHandleOnly(), new OneHandleOnly(), supplied);
            final var suppliers = rows.iterator();
            final var mapper = BiRowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> suppliers.next());
            final var extractor = BiResultExtractor.toList(mapper);

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
            verify(kept).free();
            verify(dropped).free();
            verify(borrowed, never()).free();
        }

        @ParameterizedTest
        @CsvSource({ "RowMapper,true", "RowMapper,false", "BiRowMapper,true", "BiRowMapper,false", "builder,true", "builder,false" })
        void aSetCanDeclineABlobHeldByAnotherRow(final String factory, final boolean retainedFirst) throws SQLException {
            final ResultSet rs = resultSet(2);
            final SerialBlob shared = new SerialBlob(new byte[] { 1, 2 });
            final SerialBlob equal = new SerialBlob(new byte[] { 1, 2 });
            final SerialBlob dropped = new SerialBlob(new byte[] { 1, 2 });
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getBlob(1)).thenReturn(retainedFirst ? shared : equal, retainedFirst ? equal : shared);
            when(rs.getBlob(2)).thenReturn(retainedFirst ? dropped : shared, retainedFirst ? shared : dropped);

            final IntFunction<Set<Object>> supplier = size -> new HashSet<>();
            final var getter = ColumnGetter.GET_BLOB;
            final List<Set<Object>> result = switch (factory) {
                case "RowMapper" -> ResultExtractor.toList(RowMapper.toCollection(getter, supplier)).apply(rs);
                case "BiRowMapper" -> BiResultExtractor.toList(BiRowMapper.toCollection(getter, supplier)).apply(rs, List.of("a", "b"));
                case "builder" -> ResultExtractor.toList(RowMapper.builder(getter).toCollection(supplier)).apply(rs);
                default -> throw new AssertionError(factory);
            };

            assertSame(shared, result.get(retainedFirst ? 0 : 1).iterator().next());
            assertSame(equal, result.get(retainedFirst ? 1 : 0).iterator().next());
            assertEquals(2, shared.length());
            assertEquals(2, equal.length());
            assertThrows(SerialException.class, dropped::length);
        }

        @Test
        void theIdenticalHandleDeclinedByASetIsKept() throws SQLException {
            final ResultSet rs = resultSet(2);
            final Array shared = mock(Array.class);
            when(rs.getObject(1)).thenReturn(shared);
            when(rs.getObject(2)).thenReturn(shared);

            final Set<Object> row = RowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> new HashSet<Object>()).apply(rs);

            assertEquals(Set.of(shared), row);
            verify(shared, never()).free();
        }

        @Test
        void aPrePopulatedSetKeepsTheIdenticalHandleItAlreadyHolds() throws SQLException {
            final ResultSet rs = resultSet(1);
            final Array borrowed = mock(Array.class);
            when(rs.getObject(1)).thenReturn(borrowed);

            final Set<Object> row = RowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> {
                final Set<Object> set = new HashSet<>();
                set.add(borrowed);
                return set;
            }).apply(rs);

            assertTrue(row.contains(borrowed));
            verify(borrowed, never()).free();
        }

        @Test
        void aFailedFreeOfADeclinedHandleIsReported() throws SQLException {
            final ResultSet rs = resultSet(2);
            final Array kept = mock(Array.class);
            final Array declined = mock(Array.class);
            final SQLException freeFailure = new SQLException("free");
            doThrow(freeFailure).when(declined).free();
            when(rs.getObject(1)).thenReturn(kept);
            when(rs.getObject(2)).thenReturn(declined);

            final RowMapper<OneHandleOnly> mapper = RowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> new OneHandleOnly());

            assertSame(freeFailure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(declined).free();
        }

        @Test
        void aLaterFailureAlsoFreesADeclinedHandle() throws SQLException {
            final ResultSet rs = resultSet(3);
            final Array kept = mock(Array.class);
            final Array declined = mock(Array.class);
            final SQLException failure = new SQLException("third column");
            when(rs.getObject(1)).thenReturn(kept);
            when(rs.getObject(2)).thenReturn(declined);
            when(rs.getObject(3)).thenThrow(failure);

            final RowMapper<OneHandleOnly> mapper = RowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> new OneHandleOnly());

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
            verify(kept).free();
            verify(declined).free();
        }
    }

    // 6. Collected row ownership

    @Nested
    class CollectedRowOwnershipTests {
        private ResultSet rows;

        @BeforeEach
        void setUpRows() {
            rows = mock(ResultSet.class);
        }

        private void columns(final String... names) throws SQLException {
            final ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(rows.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(names.length);
            for (int i = 0; i < names.length; i++) {
                when(meta.getColumnLabel(i + 1)).thenReturn(names[i]);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void scalarSetRejectingEqualKeysReleasesOnlyUnretainedOwnedHandles(final boolean owned) throws SQLException {
            final Array retained = mock(Array.class);
            final Array duplicate = mock(Array.class);
            columns("payload");
            when(rows.next()).thenReturn(true, true, true, false);
            when(rows.getObject(1)).thenReturn(retained, retained, duplicate);
            final BiRowMapper<Object> reader = owned ? ColumnOne.GET_OBJECT.toBiRowMapper() : (rs, labels) -> rs.getObject(1);
            final Collection<Object> set = new TreeSet<>((left, right) -> 0);
            assertSame(set, Jdbc.collectionCollector(reader, set).apply(rows));
            assertEquals(List.of(retained), List.copyOf(set));
            verify(retained, never()).free();
            verify(duplicate, owned ? times(1) : never()).free();
        }

        @Test
        void duplicateRowCanShareAHandleWithALaterAcceptedRow() throws SQLException {
            final Array first = mock(Array.class);
            final Array shared = mock(Array.class);
            final Array discarded = mock(Array.class);
            columns("id", "payload");
            when(rows.next()).thenReturn(true, true, true, true, false);
            when(rows.getObject(1)).thenReturn(1, 1, 1, 2);
            when(rows.getObject(2)).thenReturn(first, discarded, shared, shared);
            final Collection<Object> set = new TreeSet<>(Comparator.comparingInt(row -> (int) ((Object[]) row)[0]));

            Jdbc.collectionCollector(BiRowMapper.TO_ARRAY, set).apply(rows);
            assertEquals(List.of(first, shared), set.stream().map(row -> ((Object[]) row)[1]).toList());
            verify(first, never()).free();
            verify(shared, never()).free();
            verify(discarded).free();
        }

        @Test
        void emptyCursorKeepsTheSuppliedCollectionAndDoesNotNeedLabels() throws SQLException {
            final Collection<Object> result = new ArrayList<>(List.of("existing"));
            assertSame(result, Jdbc.collectionCollector(BiRowMapper.TO_ARRAY, result).apply(rows));
            assertEquals(List.of("existing"), result);
            verify(rows, never()).getMetaData();
        }

        @Test
        @SuppressWarnings("deprecation")
        void adaptingASuppliedMapPreservesLoansAndReleasesFilteredColumns() throws SQLException {
            final Array owned = mock(Array.class);
            final Array borrowed = mock(Array.class);
            columns("owned", "borrowed");
            when(rows.getObject(1)).thenReturn(owned);
            final RowExtractor extractor = RowExtractor.builder().get(2, (rs, i) -> borrowed).build();
            final var mapper = BiRowMapper.toMap(extractor, (name, value) -> false, HashMap::new).toRowMapper().toBiRowMapper();

            assertTrue(mapper.apply(rows, List.of("owned", "borrowed")).isEmpty());
            verify(owned).free();
            verify(borrowed, never()).free();
        }

        @Test
        void mapReaderReleasesAnOwnedValueWhenTheEntryFilterDeclinesIt() throws SQLException {
            final Array value = mock(Array.class);
            when(rows.getArray(1)).thenReturn(value);
            final Jdbc.OwnedRowExtractor extractor = (rs, output) -> output[0] = rs.getArray(1);
            final var mapper = BiRowMapper.toMap(extractor, (name, item) -> false, HashMap::new);
            assertTrue(mapper.apply(rows, List.of("payload")).isEmpty());
            verify(value).free();
        }

        @Test
        void unresolvedNestedLabelsFallBackToObjectReadsWithoutShiftingMappedColumns() throws SQLException {
            final List<String> names = List.of("code.child", "detail.unknown.child", "other.id", "detail.id");
            final var mapper = BiRowMapper.toMap(RowExtractor.forType(Projection.class, names));
            when(rows.getObject(1)).thenReturn("a");
            when(rows.getObject(2)).thenReturn("b");
            when(rows.getObject(3)).thenReturn("c");
            when(rows.getLong(4)).thenReturn(92L);

            assertEquals(Map.of("code.child", "a", "detail.unknown.child", "b", "other.id", "c", "detail.id", 92L), mapper.apply(rows, names));
        }
    }

    // 7. Filtered map & collector handle ownership

    @Nested
    class FilteredMapOwnershipTests {
        private static final BiPredicate<String, Object> ALL = (key, value) -> true;

        @Test
        void aHandleRejectedByTheEntryFilterIsFreed() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array payload = mock(Array.class);
            when(rs.getObject(1)).thenReturn(payload);
            when(rs.getObject(2)).thenReturn(7);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> !"payload".equals(key), IntFunctions.ofMap());

            assertEquals(Map.of("id", 7), mapper.apply(rs, List.of("payload", "id")));
            verify(payload).free();
        }

        @Test
        void aRejectedHandleThatARetainedEntryHoldsIsKept() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            final Array rejected = mock(Array.class);
            when(rs.getObject(1)).thenReturn(shared);
            when(rs.getObject(2)).thenReturn(shared);
            when(rs.getObject(3)).thenReturn(rejected);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofLinkedHashMap());

            final Map<String, Object> row = mapper.apply(rs, new LinkedList<>(List.of("a", "b", "c")));

            assertEquals(Map.of("a", shared), row);
            verify(shared, never()).free();
            verify(rejected).free();
        }

        @Test
        void aFailedReadFreesTheHandlesAlreadyReadForTheRow() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array kept = mock(Array.class);
            final Array rejected = mock(Array.class);
            final SQLException failure = new SQLException("third column");
            when(rs.getObject(1)).thenReturn(kept);
            when(rs.getObject(2)).thenReturn(rejected);
            when(rs.getObject(3)).thenThrow(failure);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> !"b".equals(key), IntFunctions.ofMap());

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c"))));
            verify(kept).free();
            verify(rejected).free();
        }

        @Test
        void aFailingFilterFreesThePendingValue() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array pending = mock(Array.class);
            final IllegalStateException failure = new IllegalStateException("filter");
            when(rs.getObject(1)).thenReturn(pending);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> {
                throw failure;
            }, IntFunctions.ofMap());

            assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, List.of("a"))));
            verify(pending).free();
        }

        @Test
        void aHandleDisplacedByARepeatedLabelIsFreed() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array displaced = mock(Array.class);
            when(rs.getObject(1)).thenReturn(displaced);
            when(rs.getObject(2)).thenReturn(2);

            final Map<String, Object> row = BiRowMapper.toMap(ALL, IntFunctions.ofMap()).apply(rs, List.of("a", "a"));

            assertEquals(Map.of("a", 2), row);
            verify(displaced).free();
        }

        @Test
        void aPrePopulatedMapKeepsItsValuesWithTheSupplier() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array borrowed = mock(Array.class);
            final Array overwritten = mock(Array.class);
            final Array fresh = mock(Array.class);
            final Array rejected = mock(Array.class);
            final SQLException failure = new SQLException("fourth column");
            when(rs.getObject(1)).thenReturn(fresh);
            when(rs.getObject(2)).thenReturn(rejected);
            when(rs.getObject(3)).thenReturn(borrowed);
            when(rs.getObject(4)).thenThrow(failure);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> !"r".equals(key), size -> {
                final Map<String, Object> map = new LinkedHashMap<>();
                map.put("kept", borrowed);
                map.put("a", overwritten);
                return map;
            });

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "r", "r", "d"))));
            verify(borrowed, never()).free();
            verify(overwritten, never()).free();
            verify(fresh, never()).free();
            verify(rejected).free();
        }

        @Test
        void aBuiltInExtractorMapFreesARejectedHandle() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array payload = mock(Array.class);
            when(rs.getObject(1)).thenReturn(payload);
            when(rs.getObject(2)).thenReturn(7);
            final List<String> labels = List.of("payload", "id");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels),
                    (key, value) -> !"payload".equals(key), IntFunctions.ofMap());

            assertEquals(Map.of("id", 7), mapper.apply(rs, labels));
            verify(payload).free();
        }

        @Test
        void aFailedBuiltInExtractionFreesTheHandlesItRead() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array read = mock(Array.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getObject(1)).thenReturn(read);
            when(rs.getObject(2)).thenThrow(failure);
            final List<String> labels = List.of("a", "b");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels));

            assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, labels)));
            verify(read).free();
        }

        @Test
        void aFailingFilterFreesEveryExtractedHandle() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array first = mock(Array.class);
            final SQLXML unvisited = mock(SQLXML.class);
            final IllegalStateException failure = new IllegalStateException("filter");
            when(rs.getObject(1)).thenReturn(first);
            when(rs.getObject(2)).thenReturn(unvisited);
            final List<String> labels = List.of("a", "b");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels), (key, value) -> {
                throw failure;
            }, IntFunctions.ofMap());

            assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, labels)));
            verify(first).free();
            verify(unvisited).free();
        }

        @Test
        void aBuiltInExtractorMapFreesAHandleDisplacedByCollidingKeys() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array displaced = mock(Array.class);
            when(rs.getObject(1)).thenReturn(displaced);
            when(rs.getObject(2)).thenReturn(2);
            final List<String> labels = List.of("a1", "a2");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels), label -> label.substring(0, 1),
                    IntFunctions.ofMap());

            assertEquals(Map.of("a", 2), mapper.apply(rs, labels));
            verify(displaced).free();
        }

        @Test
        void aCustomExtractorKeepsItsValues() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array borrowed = mock(Array.class);
            final RowExtractor extractor = (resultSet, row) -> {
                row[0] = borrowed;
                row[1] = 2;
            };

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(extractor, (key, value) -> !"a".equals(key), IntFunctions.ofMap());

            assertEquals(Map.of("b", 2), mapper.apply(rs, List.of("a", "b")));
            verify(borrowed, never()).free();
        }

        @Test
        void theMappersStayCallerDataOutsideTheCollector() {
            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> true, IntFunctions.ofMap());
            assertSame(ResultShape.OTHER, ResultShape.forMapper(mapper));
            assertSame(ResultShape.OTHER, ResultShape.forExtractor(BiResultExtractor.toList(mapper), false));
        }

        @Test
        void aHandleRejectedByALaterRowStaysValidForTheRowThatHoldsIt() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            final Array unshared = mock(Array.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(shared, 2);
            when(rs.getObject(2)).thenReturn(1, shared);
            when(rs.getObject(3)).thenReturn(1, unshared);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofMap());
            final List<Map<String, Object>> rows = BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b", "c"));

            assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
            verify(shared, never()).free();
            verify(unshared).free();
        }

        @Test
        void aHandleRejectedByAnEarlierRowStaysValidForALaterRow() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(1, shared);
            when(rs.getObject(2)).thenReturn(shared, 2);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofMap());
            final List<Map<String, Object>> rows = BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b"));

            assertEquals(List.of(Map.of("a", 1), Map.of("a", shared)), rows);
            verify(shared, never()).free();
        }

        @Test
        void aBuiltInExtractorMapKeepsAHandleThatAnotherRowHolds() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(shared, 2);
            when(rs.getObject(2)).thenReturn(1, shared);
            final List<String> labels = List.of("a", "b");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels), (key, value) -> "a".equals(key),
                    IntFunctions.ofMap());
            final List<Map<String, Object>> rows = BiResultExtractor.toList(mapper).apply(rs, labels);

            assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
            verify(shared, never()).free();
        }

        @Test
        void aReentrantExtractionKeepsItsOwnCollectorScope() throws SQLException {
            final ResultSet outer = mock(ResultSet.class);
            final ResultSet inner = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            final SQLXML discarded = mock(SQLXML.class);
            final List<String> labels = List.of("a", "b");
            when(outer.getObject(1)).thenReturn(3);
            when(inner.next()).thenReturn(true, true, false);
            when(inner.getObject(1)).thenReturn(shared, 2);
            when(inner.getObject(2)).thenReturn(discarded, shared);
            final AtomicReference<BiResultExtractor<List<Map<String, Object>>>> nested = new AtomicReference<>();
            final AtomicReference<List<Map<String, Object>>> result = new AtomicReference<>();
            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels), (key, value) -> {
                final var collector = nested.getAndSet(null);
                if (collector != null) {
                    try {
                        result.set(collector.apply(inner, labels));
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                }
                return "a".equals(key);
            }, IntFunctions.ofMap());
            nested.set(BiResultExtractor.toList(mapper));

            assertEquals(Map.of("a", 3), mapper.apply(outer, labels));
            assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), result.get());
            verify(shared, never()).free();
            verify(discarded).free();
        }

        @Test
        void aBuiltInExtractorMapCollisionKeepsAHandleThatAnotherRowHolds() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML shared = mock(SQLXML.class);
            final Array lost = mock(Array.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(lost, shared);
            when(rs.getObject(2)).thenReturn(shared, 2);
            final List<String> labels = List.of("a1", "a2");

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(NamedItem.class, labels), label -> label.substring(0, 1),
                    IntFunctions.ofMap());
            final List<Map<String, Object>> rows = BiResultExtractor.toList(mapper).apply(rs, labels);

            assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
            verify(shared, never()).free();
            verify(lost).free();
        }

        @Test
        void aLaterRowFailureReleasesTheHandlesOfCompletedRows() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array completed = mock(Array.class);
            final SQLXML partial = mock(SQLXML.class);
            final SQLException failure = new SQLException("second row");
            when(rs.next()).thenReturn(true, true);
            when(rs.getObject(1)).thenReturn(completed, partial);
            when(rs.getObject(2)).thenReturn(1).thenThrow(failure);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> true, IntFunctions.ofLinkedHashMap());
            final BiResultExtractor<List<Map<String, Object>>> extractor = BiResultExtractor.toList(mapper);

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
            verify(completed).free();
            verify(partial).free();
        }

        @Test
        void aLaterRowFailureKeepsThePrePopulatedMapsWithTheSupplier() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array borrowed = mock(Array.class);
            final Array overwritten = mock(Array.class);
            final SQLXML fresh = mock(SQLXML.class);
            final Array owned = mock(Array.class);
            final SQLException failure = new SQLException("third row");
            final AtomicInteger calls = new AtomicInteger();
            final IntFunction<Map<String, Object>> supplier = size -> {
                final Map<String, Object> map = new LinkedHashMap<>();
                if (calls.incrementAndGet() == 1) {
                    map.put("kept", borrowed);
                    map.put("a", overwritten);
                }
                return map;
            };
            when(rs.next()).thenReturn(true, true, true);
            when(rs.getObject(1)).thenReturn(fresh, owned).thenThrow(failure);
            when(rs.getObject(2)).thenReturn(1, overwritten);
            when(rs.getObject(3)).thenReturn(1, borrowed);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> "a".equals(key), supplier);
            final BiResultExtractor<List<Map<String, Object>>> extractor = BiResultExtractor.toList(mapper);

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "r", "s"))));
            verify(borrowed, never()).free();
            verify(overwritten, never()).free();
            verify(fresh, never()).free();
            verify(owned).free();
        }

        @Test
        void aFailedFreeOfARejectedHandleKeepsThePrePopulatedMapValues() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final Array borrowed = mock(Array.class);
            final Array fresh = mock(Array.class);
            final SQLXML broken = mock(SQLXML.class);
            final SQLException freeFailure = new SQLException("free");
            doThrow(freeFailure).when(broken).free();
            when(rs.getObject(1)).thenReturn(fresh);
            when(rs.getObject(2)).thenReturn(borrowed);
            when(rs.getObject(3)).thenReturn(fresh);
            when(rs.getObject(4)).thenReturn(broken);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap((key, value) -> "a".equals(key), size -> {
                final Map<String, Object> map = new LinkedHashMap<>();
                map.put("kept", borrowed);
                return map;
            });

            assertSame(freeFailure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "r", "s", "x"))));
            verify(borrowed, never()).free();
            verify(fresh, never()).free();
            verify(broken).free();
        }
    }

    // 8. Pre-populated map rejected handle release

    @Nested
    class PrePopulatedMapOwnershipTests {
        private static final IllegalStateException REJECTED = new IllegalStateException("rejected key");

        private static Map<String, Object> prePopulated(final Object borrowed) {
            final Map<String, Object> map = new HashMap<>() {
                private static final long serialVersionUID = 1L;

                @Override
                public Object put(final String key, final Object value) {
                    if ("bad".equals(key)) {
                        throw REJECTED;
                    }
                    return super.put(key, value);
                }
            };
            map.put("pre", borrowed);
            return map;
        }

        @ParameterizedTest
        @ValueSource(strings = { "biToMap", "biToMapCollector", "builderToMap", "builderToMapCollector" })
        void aValueTheSuppliedMapRejectsIsFreed(final String kind) throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "bad");
            final Array borrowed = mock(Array.class);
            final Array put = mock(Array.class);
            final Array rejected = mock(Array.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn(put);
            when(rs.getObject(2)).thenReturn(rejected);
            final Map<String, Object> map = prePopulated(borrowed);
            final List<String> labels = List.of("a", "bad");

            final BiRowMapper<Map<String, Object>> biMapper = BiRowMapper.toMap(Function.identity(), size -> map);
            final RowMapper<Map<String, Object>> mapper = RowMapper.builder().toMap(size -> map);
            final Exception thrown = assertThrows(IllegalStateException.class, () -> {
                switch (kind) {
                    case "biToMap" -> biMapper.apply(rs, labels);
                    case "biToMapCollector" -> BiResultExtractor.toList(biMapper).apply(rs, labels);
                    case "builderToMap" -> mapper.apply(rs);
                    case "builderToMapCollector" -> ResultExtractor.toList(mapper).apply(rs);
                    default -> throw new AssertionError(kind);
                }
            });

            assertSame(REJECTED, thrown);
            verify(rejected).free();
            verify(put, never()).free();
            verify(borrowed, never()).free();
            assertEquals(Map.of("pre", borrowed, "a", put), Map.copyOf(map));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aRejectedHandleTheSupplierAlreadyHoldsIsKept(final boolean collector) throws SQLException {
            final ResultSet rs = resultSetWithLabels("a", "bad");
            final Array borrowed = mock(Array.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn("x");
            when(rs.getObject(2)).thenReturn(borrowed);
            final Map<String, Object> map = prePopulated(borrowed);
            final RowMapper<Map<String, Object>> mapper = RowMapper.builder().toMap(size -> map);

            assertSame(REJECTED, assertThrows(IllegalStateException.class, () -> {
                if (collector) {
                    ResultExtractor.toList(mapper).apply(rs);
                } else {
                    mapper.apply(rs);
                }
            }));
            verify(borrowed, never()).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anOverwrittenSupplierHandleIsKeptWhenALaterValueIsRejected(final boolean collector) throws SQLException {
            final ResultSet rs = resultSetWithLabels("pre", "bad");
            final Array borrowed = mock(Array.class);
            final Array rejected = mock(Array.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn("x");
            when(rs.getObject(2)).thenReturn(rejected);
            final Map<String, Object> map = prePopulated(borrowed);
            final RowMapper<Map<String, Object>> mapper = RowMapper.builder().toMap(size -> map);

            assertSame(REJECTED, assertThrows(IllegalStateException.class, () -> {
                if (collector) {
                    ResultExtractor.toList(mapper).apply(rs);
                } else {
                    mapper.apply(rs);
                }
            }));
            verify(rejected).free();
            verify(borrowed, never()).free();
        }
    }

    // 9. RowExtractor lent & mixed handle ownership

    @Nested
    class RowExtractorLentHandleTests {
        private static ResultSet twoRowResultSet(final String... labels) throws SQLException {
            final ResultSet rs = resultSetWithLabels(labels);
            when(rs.next()).thenReturn(true, true, false);
            return rs;
        }

        private static RowExtractor extractor(final boolean fixedLabels, final String... labels) {
            return fixedLabels ? RowExtractor.forType(LentRow.class, List.of(labels)) : RowExtractor.forType(LentRow.class);
        }

        @Test
        void builderFreesRejectedAndPartiallyStoredHandlesButLeavesReusedSlotsAlone() throws SQLException {
            final ResultSet rs = twoRowResultSet("payload", "name");
            final Blob rejected = mock(Blob.class);
            final Blob partial = mock(Blob.class);
            final Blob stale = mock(Blob.class);
            final SQLException failure = new SQLException("second column");
            when(rs.getBlob(1)).thenReturn(rejected, partial);
            when(rs.getString(2)).thenThrow(failure);
            final RowExtractor extractor = RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).getString(2).build();

            assertThrows(ArrayStoreException.class, () -> extractor.accept(rs, new String[2]));
            final Object[] buffer = { null, stale, stale };
            assertSame(failure, assertThrows(SQLException.class, () -> extractor.accept(rs, buffer)));
            verify(rejected).free();
            verify(partial).free();
            verify(stale, never()).free();
        }

        @Test
        void failedCloseAfterMixedExtractionProtectsTheBorrowedHandle() throws SQLException {
            final ResultSet rs = twoRowResultSet("payload", "loan");
            final Blob owned = mock(Blob.class);
            final Blob loan = mock(Blob.class);
            when(rs.getBlob(1)).thenReturn(owned);
            final AssertionError failure = new AssertionError("cursor close");
            doThrow(failure).when(rs).close();
            final RowExtractor extractor = RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).get(2, (cursor, index) -> loan).build();

            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(rs, 0, 1, extractor, true)));
            verify(owned).free();
            verify(loan, never()).free();
        }

        @Test
        void mixedBuilderReleasesOwnedHandlesOnceAcrossBufferedAndPartialRows() throws SQLException {
            final ResultSet rs = twoRowResultSet("payload", "loan", "name");
            final Blob owned = mock(Blob.class);
            final Blob loan = mock(Blob.class);
            final SQLException failure = new SQLException("second row");
            when(rs.getBlob(1)).thenReturn(owned);
            when(rs.getString(3)).thenReturn("a").thenThrow(failure);
            final RowExtractor extractor = RowExtractor.builder()
                    .get(1, ColumnGetter.GET_BLOB)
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
            final ResultSet rs = twoRowResultSet("payload", "loan");
            final Blob owned = mock(Blob.class);
            final Blob loan = shared ? owned : mock(Blob.class);
            when(rs.getBlob(1)).thenReturn(owned);
            final RowExtractor extractor = RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).get(2, (cursor, index) -> loan).build();
            final var mapper = BiRowMapper.toMap(extractor, (key, value) -> false, HashMap::new);
            assertEquals(0, mapper.apply(rs, List.of("payload", "loan")).size());
            verify(loan, never()).free();
            if (!shared) {
                verify(owned).free();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aFailedReadKeepsHandlesLentThroughBroadlyTypedColumns(final boolean fixedLabels) throws SQLException {
            final String[] labels = { "payload", "document", "content", "name" };
            final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
            final Blob first = mock(Blob.class);
            final SQLException failure = new SQLException("second row");
            when(rs.getString(1)).thenReturn("a", "b");
            when(rs.getBlob(2)).thenReturn(first).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor(fixedLabels, labels)).apply(rs)));

            verify(first).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void disposableRowFailureProtectsAnUnmappedColumnAlsoLentByAProperty(final boolean byLabel) throws SQLException {
            final List<String> labels = List.of("unmapped", "xml", "other", "name");
            final ResultSet rs = twoRowResultSet(labels.toArray(String[]::new));
            final LentXml loan = new LentXml();
            final SQLXML owned = mock(SQLXML.class);
            final SQLException failure = new SQLException("last column");
            when(rs.getObject(1)).thenReturn(loan);
            when(rs.getSQLXML(2)).thenReturn(loan);
            when(rs.getObject(3)).thenReturn(owned);
            when(rs.getString(4)).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (byLabel) {
                    BiRowMapper.toDisposableObjArray(LentFinalClassRow.class).apply(rs, labels);
                } else {
                    RowMapper.toDisposableObjArray(LentFinalClassRow.class).apply(rs);
                }
            }));
            assertEquals(0, loan.freed);
            verify(owned).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aFailedReadKeepsHandlesLentThroughAHolderOrAFinalHandleClass(final boolean fixedLabels) throws SQLException {
            final String[] labels = { "optional", "xml", "name" };
            final ResultSet rs = twoRowResultSet(labels);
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

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anExtractorReusedForAnotherLayoutStillKeepsLentHandles(final boolean lentAtAnotherPosition) throws SQLException {
            final RowExtractor extractor = RowExtractor.forType(LentRow.class);
            final ResultSet previous = lentAtAnotherPosition ? twoRowResultSet("name", "content") : twoRowResultSet("name");
            when(previous.getString(1)).thenReturn("a");
            final Object[] row = new Object[lentAtAnotherPosition ? 2 : 1];
            extractor.accept(previous, row);
            assertEquals("a", row[0]);

            final ResultSet rs = twoRowResultSet("content", "payload");
            final Clob content = mock(Clob.class);
            when(rs.getClob(1)).thenReturn(content);
            when(rs.getBlob(2)).thenThrow(new SQLException("first row"));

            assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor).apply(rs));

            verify(content, never()).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aDirectCallReleasesTheHandlesReadBeforeTheFailure(final boolean fixedLabels) throws SQLException {
            for (final String failing : new String[] { "name", "unmapped" }) {
                final String[] labels = { "payload", failing };
                final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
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
            final ResultSet rs = twoRowResultSet(labels);
            final Blob owned = mock(Blob.class);
            final Clob lent = mock(Clob.class);
            when(rs.getBlob(1)).thenReturn(owned);
            when(rs.getClob(2)).thenReturn(lent);

            assertThrows(ArrayStoreException.class, () -> extractor(fixedLabels, labels).accept(rs, new Blob[2]));

            verify(owned).free();
            verify(lent, never()).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aFailedDatasetReadReleasesEachHandleOnce(final boolean fixedLabels) throws SQLException {
            final String[] labels = { "payload", "name" };
            final ResultSet rs = twoRowResultSet(labels);
            final Blob first = mock(Blob.class);
            final Blob second = mock(Blob.class);
            final SQLException failure = new SQLException("second row");
            when(rs.getBlob(1)).thenReturn(first, second);
            when(rs.getString(2)).thenReturn("a").thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toDataset(extractor(fixedLabels, labels)).apply(rs)));

            verify(first).free();
            verify(second).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aFailedReadKeepsAHandleLentAsANumberOrADate(final boolean fixedLabels) throws SQLException {
            final String[] labels = { "number", "time", "amount", "created", "name" };
            final ResultSet rs = twoRowResultSet(labels);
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

    // 10. Merged list & merged container handle ownership

    @Nested
    class MergedListOwnershipTests {
        private static ResultSet repeatedContainerId(final Array first, final Array second) throws SQLException {
            final ResultSet rows = resultSetWithLabels("id", "payload");
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getLong(1)).thenReturn(7L);
            when(rows.getObject(1)).thenReturn(7L);
            when(rows.getObject(2)).thenReturn(first, second);
            return rows;
        }

        private static ResultSet oneMergeItemRow(final Array tags) throws SQLException {
            final ResultSet rs = resultSetWithLabels("id", "name", "tags");
            when(rs.next()).thenReturn(true, false);
            when(rs.getLong(1)).thenReturn(7L);
            when(rs.getObject(1)).thenReturn(7L);
            when(rs.getString(2)).thenReturn("seven");
            when(rs.getObject(2)).thenReturn("seven");
            when(rs.getArray(3)).thenReturn(tags);
            when(rs.getObject(3)).thenReturn(tags);
            return rs;
        }

        private static ResultSet mergeRows(final Object[]... rows) throws SQLException {
            return labeledMergeRows(new String[] { "id", "tags", "children.id", "children.data" }, rows);
        }

        private static ResultSet labeledMergeRows(final String[] labels, final Object[]... rows) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            final int columnCount = rows[0].length;
            when(rs.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(columnCount);
            for (int i = 0; i < columnCount; i++) {
                when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
                when(metadata.getColumnName(i + 1)).thenReturn(labels[i]);
            }
            final int[] cursor = { -1 };
            when(rs.next()).thenAnswer(invocation -> ++cursor[0] < rows.length);
            when(rs.getObject(anyInt())).thenAnswer(invocation -> rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
            when(rs.getLong(anyInt())).thenAnswer(invocation -> (Long) rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
            when(rs.getArray(anyInt())).thenAnswer(invocation -> rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
            return rs;
        }

        @Test
        void mapOfArraysMayStillHoldOneOfTheMergedHandles() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final var merged = ResultExtractor.toMergedList(ContainerEntity.class).apply(repeatedContainerId(first, second));
            assertEquals(1, merged.size());
            final var parts = (Object[]) ((Map<?, ?>) merged.getFirst().getPayload()).get("parts");
            final Array retained = (Array) parts[1];
            assertTrue(retained == first || retained == second);
            verify(retained, never()).free();
            verify(retained == first ? second : first).free();
        }

        @Test
        void unreadableMappedPropertyPreventsGuessingWhichHandleWasRetained() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final var merged = ResultExtractor.toMergedList(WriteOnlyContainerEntity.class).apply(repeatedContainerId(first, second));
            assertEquals(1, merged.size());
            verify(first, never()).free();
            verify(second, never()).free();
        }

        @Test
        void cyclicHolderDoesNotRetainEitherReplacedLocator() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final var merged = ResultExtractor.toMergedList(CyclicContainerEntity.class).apply(repeatedContainerId(first, second));
            assertEquals(1, merged.size());
            verify(first).free();
            verify(second).free();
        }

        @Test
        void failedMergeByIdPropertyFreesTheReadHandles() throws SQLException {
            final Array tags = mock(Array.class);
            final ResultSet rs = oneMergeItemRow(tags);

            assertThrows(RuntimeException.class, () -> ResultExtractor.toMergedList(MergeItem.class, "noSuchProperty").apply(rs));
            verify(tags).free();
        }

        @Test
        void failedMergeByCompositeKeyFreesTheReadHandles() throws SQLException {
            final Array tags = mock(Array.class);
            final ResultSet rs = oneMergeItemRow(tags);

            assertThrows(RuntimeException.class, () -> ResultExtractor.toMergedList(MergeItem.class, List.of("id", "noSuchProperty")).apply(rs));
            verify(tags).free();
        }

        @Test
        void successfulMergeHandsTheHandleToTheEntity() throws SQLException {
            final Array tags = mock(Array.class);
            final ResultSet rs = oneMergeItemRow(tags);

            final List<MergeItem> merged = ResultExtractor.toMergedList(MergeItem.class).apply(rs);

            assertEquals(1, merged.size());
            assertEquals(7L, merged.get(0).getId());
            assertSame(tags, merged.get(0).getTags());
            verify(tags, never()).free();
        }

        @Test
        void aTypedOptionalReleasesOnlyTheDisplacedHandle() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second });

            final var merged = ResultExtractor.toMergedList(OptionalMergeParent.class).apply(rs);
            assertEquals(1, merged.size());
            final Array kept = merged.get(0).getTags().orElseThrow();
            assertTrue(kept == first || kept == second);
            verify(kept == first ? second : first).free();
            verify(kept, never()).free();
        }

        @Test
        void aSetterMayWrapTheRetainedHandleAndUnrelatedComputedGettersAreNeverInvoked() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second });

            final var merged = ResultExtractor.toMergedList(WrappingMergeParent.class, "id").apply(rs);
            assertEquals(1, merged.size());
            assertEquals(0, merged.get(0).extraReads);
            final Array kept = (Array) ((Optional<?>) merged.get(0).getTags()).orElseThrow();
            assertTrue(kept == first || kept == second);
            verify(kept == first ? second : first).free();
            verify(kept, never()).free();
        }

        @Test
        void nestedHoldersProtectTheSameHandleAcrossEntities() throws SQLException {
            final Array shared = mock(Array.class);
            final Array other = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, shared }, new Object[] { 7L, other }, new Object[] { 8L, shared });

            final var merged = ResultExtractor.toMergedList(NestedHoldersMergeParent.class, "id").apply(rs);
            assertEquals(2, merged.size());
            for (final NestedHoldersMergeParent parent : merged) {
                final Holder<?> holder = (Holder<?>) ((Optional<?>) parent.getTags()).orElseThrow();
                final Object handle = ((u.Optional<?>) ((u.Nullable<?>) holder.value()).orElseNull()).orElseNull();
                verify((Array) handle, never()).free();
            }
            verify(shared, never()).free();
        }

        @Test
        void aFailedMergeReleasesWrappedHandlesOnce() throws SQLException {
            final Array shared = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, shared }, new Object[] { 8L, shared });
            final var extractor = ResultExtractor.toMergedList(OptionalMergeParent.class, "missing");
            assertThrows(RuntimeException.class, () -> extractor.apply(rs));
            verify(shared).free();
        }

        @Test
        void aFailedFreeAlsoReleasesWrappedHandlesOfUndeliveredEntities() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final SQLException failure = new SQLException("free");
            doThrow(failure).when(first).free();
            doThrow(failure).when(second).free();
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second });
            assertSame(failure, assertThrows(SQLException.class, () -> ResultExtractor.toMergedList(OptionalMergeParent.class).apply(rs)));
            verify(first).free();
            verify(second).free();
        }

        @Test
        void aHandleReplacedByARepeatedIdIsFreed() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second });

            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);

            assertEquals(1, merged.size());
            final Array kept = merged.get(0).getTags();
            assertTrue(kept == first || kept == second);
            final Array dropped = kept == first ? second : first;
            verify(dropped).free();
            verify(kept, never()).free();
        }

        @Test
        void everyMergeOverloadFreesTheReplacedHandle() throws SQLException {
            for (int overload = 0; overload < 2; overload++) {
                final Array first = mock(Array.class);
                final Array second = mock(Array.class);
                final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second });

                final List<MergeParent> merged = (overload == 0 ? ResultExtractor.toMergedList(MergeParent.class, "id")
                        : ResultExtractor.toMergedList(MergeParent.class, List.of("id"))).apply(rs);

                assertEquals(1, merged.size());
                final Array kept = merged.get(0).getTags();
                verify(kept == first ? second : first).free();
                verify(kept, never()).free();
            }
        }

        @Test
        void handlesOfDistinctEntitiesAreKept() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 8L, second });

            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);

            assertEquals(2, merged.size());
            verify(first, never()).free();
            verify(second, never()).free();
        }

        @Test
        void aSharedHandleThatAnEntityStillHoldsIsKept() throws SQLException {
            final Array shared = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, shared }, new Object[] { 7L, shared });

            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);

            assertSame(shared, merged.get(0).getTags());
            verify(shared, never()).free();
        }

        @Test
        void tableAliasRetainsTheHandleDeliveredToASingleBeanProperty() throws SQLException {
            final Array data = mock(Array.class);
            final ResultSet rs = labeledMergeRows(new String[] { "id", "ch.id", "ch.data" }, new Object[] { 7L, 10L, data }, new Object[] { 7L, 10L, data });
            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);
            assertEquals(1, merged.size());
            assertSame(data, merged.getFirst().getPrimary().getData());
            verify(data, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "children.grand", "children.grands" })
        void multiLevelPathsRetainTheDeliveredHandles(final String path) throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final ResultSet rs = labeledMergeRows(new String[] { "id", "children.id", path + ".id", path + ".data" }, new Object[] { 7L, 10L, 1L, first },
                    new Object[] { 7L, 10L, 2L, second });
            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);
            assertEquals(1, merged.size());
            final List<MergeChild> children = merged.getFirst().getChildren();
            final List<Array> handles = children.getFirst().getGrands().stream().map(MergeGrand::getData).toList();
            assertEquals(List.of(first, second), handles);
            verify(first, never()).free();
            verify(second, never()).free();
        }

        @Test
        void handlesHeldByNestedEntitiesAreKept() throws SQLException {
            final Array parentFirst = mock(Array.class);
            final Array parentSecond = mock(Array.class);
            final Array childTen = mock(Array.class);
            final Array childEleven = mock(Array.class);
            final ResultSet rs = mergeRows(new Object[] { 7L, parentFirst, 10L, childTen }, new Object[] { 7L, parentSecond, 11L, childEleven });

            final List<MergeParent> merged = ResultExtractor.toMergedList(MergeParent.class).apply(rs);

            assertEquals(1, merged.size());
            final MergeParent parent = merged.get(0);
            final List<Array> childData = new ArrayList<>();
            for (final MergeChild child : parent.getChildren()) {
                childData.add(child.getData());
            }
            assertEquals(Set.of(childTen, childEleven), Set.copyOf(childData));
            verify(childTen, never()).free();
            verify(childEleven, never()).free();
            final Array kept = parent.getTags();
            verify(kept, never()).free();
            verify(kept == parentFirst ? parentSecond : parentFirst).free();
        }

        @Test
        void aFailedFreeReleasesEveryHandleAndIsReported() throws SQLException {
            final Array first = mock(Array.class);
            final Array second = mock(Array.class);
            final Array other = mock(Array.class);
            final SQLException freeFailure = new SQLException("free");
            doThrow(freeFailure).when(first).free();
            doThrow(freeFailure).when(second).free();
            final ResultSet rs = mergeRows(new Object[] { 7L, first }, new Object[] { 7L, second }, new Object[] { 8L, other });

            assertSame(freeFailure, assertThrows(SQLException.class, () -> ResultExtractor.toMergedList(MergeParent.class).apply(rs)));
            verify(first).free();
            verify(second).free();
            verify(other).free();
        }
    }

    // 11. Nested page query ownership

    @Nested
    class NestedPageOwnershipTests {
        private static final String OUTER = "SELECT tags FROM documents";
        private static final String INNER = "SELECT tags FROM revisions";

        private Connection pageConnection;
        private ResultSetMetaData pageMetaData;

        @BeforeEach
        void setUpPageMocks() throws SQLException {
            pageConnection = mock(Connection.class);
            pageMetaData = mock(ResultSetMetaData.class);
            final DatabaseMetaData dbMetaData = mock(DatabaseMetaData.class);
            when(dbMetaData.getDatabaseProductName()).thenReturn("MySQL");
            when(dbMetaData.getDatabaseProductVersion()).thenReturn("8");
            when(pageConnection.getMetaData()).thenReturn(dbMetaData);
        }

        private ResultSet cursor(final Array first, final Array... remaining) throws SQLException {
            final ResultSet rows = mock(ResultSet.class);
            when(rows.getMetaData()).thenReturn(pageMetaData);
            final var next = when(rows.next()).thenReturn(true);
            for (int i = 0; i < remaining.length; i++) {
                next.thenReturn(true);
            }
            next.thenReturn(false);
            when(rows.getObject(1)).thenReturn(first, (Object[]) remaining);
            return rows;
        }

        @Test
        void nestedFailuresRespectBothDeliveredPagesAndRestoreTheOuterScope() throws SQLException {
            final Array outer = mock(Array.class);
            final Array inner = mock(Array.class);
            final Array discardedInner = mock(Array.class);
            final Array discardedOuter = mock(Array.class);
            when(pageMetaData.getColumnCount()).thenReturn(1);
            when(pageMetaData.getColumnLabel(1)).thenReturn("tags");
            final ResultSet outerFirst = cursor(outer);
            final ResultSet outerSecond = cursor(outer, discardedOuter);
            final ResultSet innerFirst = cursor(inner);
            final ResultSet innerSecond = cursor(outer, inner, discardedInner);
            final SQLException innerFailure = new SQLException("inner cursor");
            final SQLException outerFailure = new SQLException("outer cursor");
            doThrow(innerFailure).when(innerSecond).close();
            doThrow(outerFailure).when(outerSecond).close();

            final PreparedStatement first = mock(PreparedStatement.class);
            final PreparedStatement second = mock(PreparedStatement.class);
            final PreparedStatement nestedFirst = mock(PreparedStatement.class);
            final PreparedStatement nestedSecond = mock(PreparedStatement.class);
            when(pageConnection.prepareStatement(OUTER)).thenReturn(first, second);
            when(pageConnection.prepareStatement(INNER)).thenReturn(nestedFirst, nestedSecond);
            when(first.executeQuery()).thenReturn(outerFirst);
            when(nestedFirst.executeQuery()).thenReturn(innerFirst);
            when(nestedSecond.executeQuery()).thenReturn(innerSecond);
            when(second.executeQuery()).thenAnswer(call -> {
                readThenFail(INNER, inner, innerFailure);
                verify(discardedInner).free();
                verify(outer, never()).free();
                verify(inner, never()).free();
                return outerSecond;
            });

            readThenFail(OUTER, outer, outerFailure);
            verify(discardedOuter).free();
            verify(outer, never()).free();
            verify(inner, never()).free();

            JdbcUtil.releaseUndeliveredHandle(outer, null);
            JdbcUtil.releaseUndeliveredHandle(inner, null);
            verify(outer).free();
            verify(inner).free();
        }

        private void readThenFail(final String sql, final Array delivered, final SQLException failure) {
            try (Stream<Dataset> pages = JdbcUtil.queryByPage(pageConnection, sql, 3, (query, previous) -> {
            })) {
                final Iterator<Dataset> iterator = Stream.iteratorWithoutCloseWarning(pages);
                final Dataset page = iterator.next();
                assertSame(delivered, page.get(0, 0));
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
                assertFalse(iterator.hasNext());
            }
        }
    }

    // 12. Extractor, mapper, disposable row, and EntityId ownership edge cases

    @Nested
    class ExtractorAndMapperEdgeOwnershipTests {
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

        @Test
        void extractedMapRowsReleasesOwnedHandlesWhenSupplierReturnsNullOrFillThrows() throws SQLException {
            final RowExtractor extractor = RowExtractor.forType(EntityWithBlob.class);
            final List<String> labels = List.of("payload");
            final ResultSetMetaData mdPayload = metaData("payload");

            final Blob blob1 = mock(Blob.class);
            final ResultSet rs1 = mock(ResultSet.class);
            when(rs1.getMetaData()).thenReturn(mdPayload);
            when(rs1.getBlob(1)).thenReturn(blob1);
            final BiRowMapper<Map<String, Object>> nullSupplierMapper = BiRowMapper.toMap(extractor, (k, v) -> true, size -> null);
            assertThrows(NullPointerException.class, () -> nullSupplierMapper.apply(rs1, labels));
            verify(blob1, times(1)).free();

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
            assertSame(readFailure, assertThrows(SQLException.class,
                    () -> BiRowConsumer.forDisposableObjArray((labels, row) -> called.set(true)).accept(rs3, List.of("a", "b"))));
            assertFalse(called.get());
            verify(xml, times(1)).free();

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

            final Blob badBlob = mock(Blob.class);
            final ResultSet rsBad = mock(ResultSet.class);
            when(rsBad.getBlob(1)).thenReturn(badBlob);
            assertThrows(UnsupportedOperationException.class, () -> BiRowMapper.to(OuterDoc.class, Map.of("d", "doc")).apply(rsBad, List.of("d.bad")));
            verify(badBlob, times(1)).free();
        }

        @Test
        @SuppressWarnings("unchecked")
        void biRowMapperBuilderListReleasesOwnedHandlesOnFinishCastFailure() throws SQLException {
            final Class<? extends List<?>> revClass = (Class<? extends List<?>>) ImmutableList.of(1).reversed().getClass();

            final Blob owned1 = mock(Blob.class);
            final ResultSet rs1 = mock(ResultSet.class);
            when(rs1.getBlob(1)).thenReturn(owned1);
            final BiRowMapper<? extends List<?>> ownedMapper = BiRowMapper.builder().get("b", ColumnGetter.GET_BLOB).to(revClass);
            assertThrows(ClassCastException.class, () -> ownedMapper.apply(rs1, List.of("b")));
            verify(owned1, times(1)).free();

            final Blob owned2 = mock(Blob.class);
            final Blob borrowed2 = mock(Blob.class);
            final ResultSet rs2 = mock(ResultSet.class);
            when(rs2.getBlob(1)).thenReturn(owned2);
            final ColumnGetter<Blob> borrowedGetter = (rs, idx) -> borrowed2;
            final BiRowMapper<? extends List<?>> mixedMapper = BiRowMapper.builder().get("b", ColumnGetter.GET_BLOB).get("l", borrowedGetter).to(revClass);
            assertThrows(ClassCastException.class, () -> mixedMapper.apply(rs2, List.of("b", "l")));
            verify(owned2, times(1)).free();
            verify(borrowed2, never()).free();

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

            assertSame(closeError,
                    assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(wrapped, BiResultExtractor.toList(SqlXmlBean.class))));
            assertFalse(SqlXmlBean.ANY_FREED.get());
        }

        @Test
        void toEntityIdReleasesPartialFailureNullLabelAndDisplacedHandles() throws SQLException {
            final SQLXML xml1 = mock(SQLXML.class);
            final SQLException readError = new SQLException("col 2 failed");
            final ResultSet rs1 = mock(ResultSet.class);
            when(rs1.getObject(1)).thenReturn(xml1);
            when(rs1.getObject(2)).thenThrow(readError);
            assertSame(readError, assertThrows(SQLException.class, () -> BiRowMapper.TO_ENTITY_ID.apply(rs1, List.of("a", "b"))));
            verify(xml1, times(1)).free();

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

            final SQLXML displaced = mock(SQLXML.class);
            final SQLXML kept = mock(SQLXML.class);
            final ResultSet rs3 = mock(ResultSet.class);
            when(rs3.getObject(1)).thenReturn(displaced);
            when(rs3.getObject(2)).thenReturn(kept);
            final EntityId id3 = BiRowMapper.TO_ENTITY_ID.apply(rs3, List.of("a", "a"));
            assertSame(kept, id3.get("a"));
            verify(displaced, times(1)).free();
            verify(kept, never()).free();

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

        @Test
        void rowExtractorBuilderTracksHandleOwnershipPerColumn() throws SQLException {
            final RowExtractor ownedBuilder = RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build();
            assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toDataset(ownedBuilder), false));

            final ResultSetMetaData mdB = metaData("b");
            final ResultSetMetaData mdBC = metaData("b", "c");

            final Blob b1 = mock(Blob.class);
            final ResultSet rs1 = mock(ResultSet.class);
            when(rs1.getMetaData()).thenReturn(mdB);
            when(rs1.next()).thenReturn(true).thenThrow(new SQLException("row 2 failed"));
            when(rs1.getBlob(1)).thenReturn(b1);
            assertThrows(SQLException.class, () -> JdbcUtil.extractData(rs1, 0, Integer.MAX_VALUE, ownedBuilder, true));
            verify(b1, times(1)).free();

            final Blob b2 = mock(Blob.class);
            final ResultSet rs2 = mock(ResultSet.class);
            when(rs2.getMetaData()).thenReturn(mdBC);
            when(rs2.next()).thenReturn(true, false);
            when(rs2.getBlob(1)).thenReturn(b2);
            when(rs2.getObject(2)).thenThrow(new SQLException("col 2 failed"));
            assertThrows(SQLException.class,
                    () -> JdbcUtil.extractData(rs2, 0, Integer.MAX_VALUE, RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build(), true));
            verify(b2, times(1)).free();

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

            final Blob b4 = mock(Blob.class);
            final ResultSet rs4 = mock(ResultSet.class);
            when(rs4.getMetaData()).thenReturn(mdB);
            when(rs4.getBlob(1)).thenReturn(b4);
            final BiRowMapper<Map<String, Object>> rejectMapper = BiRowMapper.toMap(RowExtractor.builder().get(1, ColumnGetter.GET_BLOB).build(),
                    (k, v) -> false, IntFunctions.ofMap());
            assertEquals(Map.of(), rejectMapper.apply(rs4, List.of("b")));
            verify(b4, times(1)).free();

            final Blob borrowed = mock(Blob.class);
            final RowExtractor customBuilder = RowExtractor.builder().get(1, (rs, idx) -> borrowed).build();
            assertEquals(ResultShape.CELLS, ResultShape.forExtractor(ResultExtractor.toDataset(customBuilder), false));
            final ResultSet rs5 = mock(ResultSet.class);
            when(rs5.getMetaData()).thenReturn(mdB);
            when(rs5.next()).thenReturn(true).thenThrow(new SQLException("fail"));
            assertThrows(SQLException.class, () -> JdbcUtil.extractData(rs5, 0, Integer.MAX_VALUE, customBuilder, true));
            verify(borrowed, never()).free();
        }
    }

    @Nested
    class TypedMapEntityIdAndDatasetOwnershipTests {

        public static final class BorrowedClobType extends AbstractType<Clob> {
            public BorrowedClobType() {
                super("JdbcHandleOwnershipBorrowedClob");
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

        public static class MixedBlobClobEntity {
            @Id
            private long id;
            private Blob payload;
            @Type(clazz = BorrowedClobType.class)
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

        public static final class BorrowedOptionalClobType extends AbstractType<Optional<Clob>> {
            public BorrowedOptionalClobType() {
                super("JdbcHandleOwnershipBorrowedOptionalClob");
            }

            @SuppressWarnings({ "unchecked", "rawtypes" })
            @Override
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

        public static class OptionalHandlesEntity {
            private Optional<Blob> jdkOpt;
            private u.Optional<Blob> abacusOpt;
            private u.Nullable<Blob> nullable;
            private Holder<Blob> holder;
            @Type(clazz = BorrowedOptionalClobType.class)
            private Optional<Clob> borrowedOpt;

            public Optional<Blob> getJdkOpt() {
                return jdkOpt;
            }

            public void setJdkOpt(final Optional<Blob> jdkOpt) {
                this.jdkOpt = jdkOpt;
            }

            public u.Optional<Blob> getAbacusOpt() {
                return abacusOpt;
            }

            public void setAbacusOpt(final u.Optional<Blob> abacusOpt) {
                this.abacusOpt = abacusOpt;
            }

            public u.Nullable<Blob> getNullable() {
                return nullable;
            }

            public void setNullable(final u.Nullable<Blob> nullable) {
                this.nullable = nullable;
            }

            public Holder<Blob> getHolder() {
                return holder;
            }

            public void setHolder(final Holder<Blob> holder) {
                this.holder = holder;
            }

            public Optional<Clob> getBorrowedOpt() {
                return borrowedOpt;
            }

            public void setBorrowedOpt(final Optional<Clob> borrowedOpt) {
                this.borrowedOpt = borrowedOpt;
            }
        }

        public static class DatasetBlobRow {
            @Id
            public long id;
            public String name;
            public Blob payload;
        }

        private ResultSet mockMixedBlobClobResultSet(final Blob ownedBlob, final Clob borrowedClob, final boolean twoRows, final boolean failOnSecondRow)
                throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(3);
            when(rsmd.getColumnLabel(1)).thenReturn("id");
            when(rsmd.getColumnLabel(2)).thenReturn("payload");
            when(rsmd.getColumnLabel(3)).thenReturn("borrowed");
            when(rs.getLong(1)).thenReturn(1L);
            when(rs.getBlob(2)).thenReturn(ownedBlob);
            when(rs.getClob(3)).thenReturn(borrowedClob);
            if (failOnSecondRow) {
                when(rs.next()).thenReturn(true).thenThrow(new SQLException("second row boom"));
            } else if (twoRows) {
                when(rs.next()).thenReturn(true, true, false);
            } else {
                when(rs.next()).thenReturn(true, false);
            }
            return rs;
        }

        @Test
        void typedMapExtractionFindOnlyOneFreesOwnedBlobButPreservesBorrowedClob() throws SQLException {
            final Blob ownedBlob = mock(Blob.class);
            final Clob borrowedClob = mock(Clob.class);
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet rs = mockMixedBlobClobResultSet(ownedBlob, borrowedClob, true, false);
            when(ps.executeQuery()).thenReturn(rs);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class));
            assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(mapper));

            verify(ownedBlob, times(1)).free();
            verify(borrowedClob, never()).free();
        }

        @Test
        void typedMapStaticLabelsAndFilterAndDatasetPreserveBorrowedClob() throws SQLException {
            final Blob staticBlob = mock(Blob.class);
            final Clob staticClob = mock(Clob.class);
            final PreparedStatement ps1 = mock(PreparedStatement.class);
            final ResultSet rs1 = mockMixedBlobClobResultSet(staticBlob, staticClob, true, false);
            when(ps1.executeQuery()).thenReturn(rs1);

            final RowExtractor staticExtractor = RowExtractor.forType(MixedBlobClobEntity.class, List.of("id", "payload", "borrowed"));
            assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps1).findOnlyOne(BiRowMapper.toMap(staticExtractor)));
            verify(staticBlob, times(1)).free();
            verify(staticClob, never()).free();

            final Blob rejectedBlob = mock(Blob.class);
            final Clob rejectedClob = mock(Clob.class);
            final ResultSet rs2 = mockMixedBlobClobResultSet(rejectedBlob, rejectedClob, false, false);
            final BiRowMapper<Map<String, Object>> filteredMapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class), (k, v) -> false,
                    IntFunctions.ofMap());
            final Map<String, Object> emptyRow = filteredMapper.apply(rs2, List.of("id", "payload", "borrowed"));
            assertTrue(emptyRow.isEmpty());
            verify(rejectedBlob, times(1)).free();
            verify(rejectedClob, never()).free();

            final Blob datasetBlob = mock(Blob.class);
            final Clob datasetClob = mock(Clob.class);
            final PreparedStatement ps3 = mock(PreparedStatement.class);
            final ResultSet rs3 = mockMixedBlobClobResultSet(datasetBlob, datasetClob, false, true);
            when(ps3.executeQuery()).thenReturn(rs3);

            assertThrows(SQLException.class, () -> new PreparedQuery(ps3).query(ResultExtractor.toDataset(RowExtractor.forType(MixedBlobClobEntity.class))));
            verify(datasetBlob, times(1)).free();
            verify(datasetClob, never()).free();

            final Blob closeFailBlob = mock(Blob.class);
            final Clob closeFailClob = mock(Clob.class);
            final ResultSet rs4 = mockMixedBlobClobResultSet(closeFailBlob, closeFailClob, false, false);
            doThrow(new AssertionError("rs close boom")).when(rs4).close();

            assertThrows(AssertionError.class,
                    () -> JdbcUtil.extractData(rs4, 0, Integer.MAX_VALUE, Jdbc.RowFilter.ALWAYS_TRUE, RowExtractor.forType(MixedBlobClobEntity.class), true));
            verify(closeFailBlob, times(1)).free();
            verify(closeFailClob, never()).free();
        }

        @Test
        void toEntityIdPreservesSharedHandleAcrossRowsAndReleasesOnFailure() throws SQLException {
            final Array sharedArray = mock(Array.class);
            final Array unretainedArray = mock(Array.class);
            final ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getObject(1)).thenReturn(sharedArray, unretainedArray);
            when(rs.getObject(2)).thenReturn(sharedArray, "overwritten");

            final List<EntityId> rows = BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(rs, List.of("a", "a"));
            assertEquals(2, rows.size());
            assertSame(sharedArray, rows.get(0).get("a"));
            assertEquals("overwritten", rows.get(1).get("a"));
            verify(sharedArray, never()).free();
            verify(unretainedArray, times(1)).free();

            final Array crossRowShared = mock(Array.class);
            final ResultSet rsShared = mock(ResultSet.class);
            when(rsShared.next()).thenReturn(true, true, false);
            when(rsShared.getObject(1)).thenReturn(crossRowShared, crossRowShared);
            when(rsShared.getObject(2)).thenReturn(crossRowShared, "v2");

            final List<EntityId> sharedRows = BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(rsShared, List.of("a", "a"));
            assertEquals(2, sharedRows.size());
            assertSame(crossRowShared, sharedRows.get(0).get("a"));
            verify(crossRowShared, never()).free();

            final Array row1Array = mock(Array.class);
            final ResultSet failingRs = mock(ResultSet.class);
            when(failingRs.next()).thenReturn(true).thenThrow(new SQLException("row 2 boom"));
            when(failingRs.getObject(1)).thenReturn(row1Array);

            assertThrows(SQLException.class, () -> BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(failingRs, List.of("a")));
            verify(row1Array, times(1)).free();

            final Array dupArray = mock(Array.class);
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet dupRs = mock(ResultSet.class);
            final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(ps.executeQuery()).thenReturn(dupRs);
            when(dupRs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(1);
            when(rsmd.getColumnLabel(1)).thenReturn("a");
            when(dupRs.next()).thenReturn(true, true, false);
            when(dupRs.getObject(1)).thenReturn(dupArray);

            assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(BiRowMapper.TO_ENTITY_ID));
            verify(dupArray, times(1)).free();
        }

        @Test
        void ownedHandlesInsideOptionalAndHoldersAreReleasedOnFailure() throws SQLException {
            final Blob b1 = mock(Blob.class);
            final Blob b2 = mock(Blob.class);
            final Blob b3 = mock(Blob.class);
            final Blob b4 = mock(Blob.class);
            final Clob borrowedClob = mock(Clob.class);

            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(ps.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(5);
            when(rsmd.getColumnLabel(1)).thenReturn("jdkOpt");
            when(rsmd.getColumnLabel(2)).thenReturn("abacusOpt");
            when(rsmd.getColumnLabel(3)).thenReturn("nullable");
            when(rsmd.getColumnLabel(4)).thenReturn("holder");
            when(rsmd.getColumnLabel(5)).thenReturn("borrowedOpt");
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getBlob(1)).thenReturn(b1);
            when(rs.getBlob(2)).thenReturn(b2);
            when(rs.getBlob(3)).thenReturn(b3);
            when(rs.getBlob(4)).thenReturn(b4);
            when(rs.getClob(5)).thenReturn(borrowedClob);

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(OptionalHandlesEntity.class));
            assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(mapper));

            verify(b1, times(1)).free();
            verify(b2, times(1)).free();
            verify(b3, times(1)).free();
            verify(b4, times(1)).free();
            verify(borrowedClob, never()).free();
        }

        @Test
        void partialTypedExtractionProtectsSharedHandleInPrepopulatedSupplierMap() throws SQLException {
            final Blob sharedBlob = mock(Blob.class);
            final Clob row1Clob = mock(Clob.class);
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(3);
            when(rsmd.getColumnLabel(1)).thenReturn("id");
            when(rsmd.getColumnLabel(2)).thenReturn("payload");
            when(rsmd.getColumnLabel(3)).thenReturn("borrowed");
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getLong(1)).thenReturn(1L, 2L);
            when(rs.getBlob(2)).thenReturn(sharedBlob, sharedBlob);
            when(rs.getClob(3)).thenReturn(row1Clob).thenThrow(new SQLException("row 2 column 3 boom"));

            final Map<String, Object> supplierMap = new HashMap<>();
            supplierMap.put("preExisting", "callerOwned");
            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class), (k, v) -> true,
                    size -> supplierMap);

            assertThrows(SQLException.class, () -> BiResultExtractor.toList(mapper).apply(rs, List.of("id", "payload", "borrowed")));
            assertSame(sharedBlob, supplierMap.get("payload"));
            verify(sharedBlob, never()).free();
            verify(row1Clob, never()).free();
        }

        @Test
        void datasetMergeProtectsBorrowedHandlesOnFailureAndDuplicateIdReplacement() throws SQLException {
            final Blob failOwnedBlob = mock(Blob.class);
            final Clob failBorrowedClob = mock(Clob.class);
            final ResultSet rsFail = mock(ResultSet.class);
            final ResultSetMetaData rsmdFail = mock(ResultSetMetaData.class);
            when(rsFail.getMetaData()).thenReturn(rsmdFail);
            when(rsmdFail.getColumnCount()).thenReturn(2);
            when(rsmdFail.getColumnLabel(1)).thenReturn("payload");
            when(rsmdFail.getColumnLabel(2)).thenReturn("borrowed");
            when(rsFail.next()).thenReturn(true, false);
            when(rsFail.getBlob(1)).thenReturn(failOwnedBlob);
            when(rsFail.getClob(2)).thenReturn(failBorrowedClob);

            assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMergedList(MixedBlobClobEntity.class).apply(rsFail));
            verify(failOwnedBlob, times(1)).free();
            verify(failBorrowedClob, never()).free();

            final Blob ownedBlob1 = mock(Blob.class);
            final Blob ownedBlob2 = mock(Blob.class);
            final Clob borrowedClob1 = mock(Clob.class);
            final Clob borrowedClob2 = mock(Clob.class);
            final ResultSet rsDup = mock(ResultSet.class);
            final ResultSetMetaData rsmdDup = mock(ResultSetMetaData.class);
            when(rsDup.getMetaData()).thenReturn(rsmdDup);
            when(rsmdDup.getColumnCount()).thenReturn(3);
            when(rsmdDup.getColumnLabel(1)).thenReturn("id");
            when(rsmdDup.getColumnLabel(2)).thenReturn("payload");
            when(rsmdDup.getColumnLabel(3)).thenReturn("borrowed");
            when(rsDup.next()).thenReturn(true, true, false);
            when(rsDup.getLong(1)).thenReturn(1L, 1L);
            when(rsDup.getBlob(2)).thenReturn(ownedBlob1, ownedBlob2);
            when(rsDup.getClob(3)).thenReturn(borrowedClob1, borrowedClob2);

            final List<MixedBlobClobEntity> merged = ResultExtractor.toMergedList(MixedBlobClobEntity.class).apply(rsDup);
            assertEquals(1, merged.size());
            assertSame(ownedBlob2, merged.get(0).getPayload());
            assertSame(borrowedClob2, merged.get(0).getBorrowed());
            verify(ownedBlob1, times(1)).free();
            verify(ownedBlob2, never()).free();
            verify(borrowedClob1, never()).free();
            verify(borrowedClob2, never()).free();
        }

        @Test
        void failedDatasetExtractionDoesNotDoubleFreeSharedHandleAcrossRows() throws SQLException {
            final Blob sharedBlob = mock(Blob.class);
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(3);
            when(rsmd.getColumnLabel(1)).thenReturn("id");
            when(rsmd.getColumnLabel(2)).thenReturn("payload");
            when(rsmd.getColumnLabel(3)).thenReturn("name");
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getLong(1)).thenReturn(1L, 2L);
            when(rs.getBlob(2)).thenReturn(sharedBlob, sharedBlob);
            when(rs.getString(3)).thenReturn("r1").thenThrow(new SQLException("row 2 name boom"));

            assertThrows(SQLException.class, () -> ResultExtractor.toDataset(RowExtractor.forType(DatasetBlobRow.class)).apply(rs));
            verify(sharedBlob, times(1)).free();
        }
    }

    @SuppressWarnings("rawtypes")
    public static final class NullElementListHandleType extends AbstractType<List> {
        public NullElementListHandleType() {
            super("NullElementListHandle");
        }

        @Override
        public Class<List> javaType() {
            return List.class;
        }

        @Override
        public com.landawn.abacus.type.Type<?> elementType() {
            return null;
        }

        @Override
        public String stringOf(final List x) {
            return x == null ? null : x.toString();
        }

        @Override
        public List valueOf(final String str) {
            return null;
        }
    }

    public static final class FinalResultSet extends org.h2.tools.SimpleResultSet {
    }

    public static final class FinalBlob extends SerialBlob {
        public FinalBlob(final byte[] bytes) throws SQLException {
            super(bytes);
        }
    }

    public static final class FinalClob extends javax.sql.rowset.serial.SerialClob {
        public FinalClob(final char[] chars) throws SQLException {
            super(chars);
        }
    }

    public static final class FinalArray extends javax.sql.rowset.serial.SerialArray {
        public FinalArray(final Array array) throws SQLException {
            super(array);
        }
    }

    public static final class FinalResultSetType extends AbstractType<FinalResultSet> {
        public FinalResultSetType() {
            super("FinalResultSetHandle");
        }

        @Override
        public Class<FinalResultSet> javaType() {
            return FinalResultSet.class;
        }

        @Override
        public FinalResultSet get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (FinalResultSet) rs.getObject(columnIndex);
        }

        @Override
        public String stringOf(final FinalResultSet x) {
            return null;
        }

        @Override
        public FinalResultSet valueOf(final String str) {
            return null;
        }
    }

    public static final class FinalBlobType extends AbstractType<FinalBlob> {
        public FinalBlobType() {
            super("FinalBlobHandle");
        }

        @Override
        public Class<FinalBlob> javaType() {
            return FinalBlob.class;
        }

        @Override
        public FinalBlob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (FinalBlob) rs.getBlob(columnIndex);
        }

        @Override
        public String stringOf(final FinalBlob x) {
            return null;
        }

        @Override
        public FinalBlob valueOf(final String str) {
            return null;
        }
    }

    public static final class FinalClobType extends AbstractType<FinalClob> {
        public FinalClobType() {
            super("FinalClobHandle");
        }

        @Override
        public Class<FinalClob> javaType() {
            return FinalClob.class;
        }

        @Override
        public FinalClob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (FinalClob) rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final FinalClob x) {
            return null;
        }

        @Override
        public FinalClob valueOf(final String str) {
            return null;
        }
    }

    public static final class FinalArrayType extends AbstractType<FinalArray> {
        public FinalArrayType() {
            super("FinalArrayHandle");
        }

        @Override
        public Class<FinalArray> javaType() {
            return FinalArray.class;
        }

        @Override
        public FinalArray get(final ResultSet rs, final int columnIndex) throws SQLException {
            return (FinalArray) rs.getArray(columnIndex);
        }

        @Override
        public String stringOf(final FinalArray x) {
            return null;
        }

        @Override
        public FinalArray valueOf(final String str) {
            return null;
        }
    }

    public static class FinalHandleSubtypesRow {
        @Type(clazz = FinalResultSetType.class)
        private FinalResultSet rs;
        @Type(clazz = FinalBlobType.class)
        private FinalBlob blob;
        @Type(clazz = FinalClobType.class)
        private FinalClob clob;
        @Type(clazz = FinalArrayType.class)
        private FinalArray arr;
        private Blob ownedBlob;
        private String text;

        public FinalResultSet getRs() {
            return rs;
        }

        public void setRs(final FinalResultSet rs) {
            this.rs = rs;
        }

        public FinalBlob getBlob() {
            return blob;
        }

        public void setBlob(final FinalBlob blob) {
            this.blob = blob;
        }

        public FinalClob getClob() {
            return clob;
        }

        public void setClob(final FinalClob clob) {
            this.clob = clob;
        }

        public FinalArray getArr() {
            return arr;
        }

        public void setArr(final FinalArray arr) {
            this.arr = arr;
        }

        public Blob getOwnedBlob() {
            return ownedBlob;
        }

        public void setOwnedBlob(final Blob ownedBlob) {
            this.ownedBlob = ownedBlob;
        }

        public String getText() {
            return text;
        }

        public void setText(final String text) {
            this.text = text;
        }
    }

    public static class LobStreamTargetBean {
        private long id;
        private java.io.PushbackReader pushbackReader;
        private java.io.FilterReader filterReader;
        private StringReader stringReader;
        private BufferedInputStream bufferedInput;
        private java.io.FilterInputStream filterInput;
        private ByteArrayInputStream byteArrayInput;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public java.io.PushbackReader getPushbackReader() {
            return pushbackReader;
        }

        public void setPushbackReader(final java.io.PushbackReader pushbackReader) {
            this.pushbackReader = pushbackReader;
        }

        public java.io.FilterReader getFilterReader() {
            return filterReader;
        }

        public void setFilterReader(final java.io.FilterReader filterReader) {
            this.filterReader = filterReader;
        }

        public StringReader getStringReader() {
            return stringReader;
        }

        public void setStringReader(final StringReader stringReader) {
            this.stringReader = stringReader;
        }

        public BufferedInputStream getBufferedInput() {
            return bufferedInput;
        }

        public void setBufferedInput(final BufferedInputStream bufferedInput) {
            this.bufferedInput = bufferedInput;
        }

        public java.io.FilterInputStream getFilterInput() {
            return filterInput;
        }

        public void setFilterInput(final java.io.FilterInputStream filterInput) {
            this.filterInput = filterInput;
        }

        public ByteArrayInputStream getByteArrayInput() {
            return byteArrayInput;
        }

        public void setByteArrayInput(final ByteArrayInputStream byteArrayInput) {
            this.byteArrayInput = byteArrayInput;
        }
    }

    public static class ContainerLocatorBean {
        private List<String> stringList;
        private String[] stringArray;
        @Type(clazz = NullElementListHandleType.class)
        private List<?> nullElemList;
        private List<Object> objectList;
        private Object[] objectArray;

        public List<String> getStringList() {
            return stringList;
        }

        public void setStringList(final List<String> stringList) {
            this.stringList = stringList;
        }

        public String[] getStringArray() {
            return stringArray;
        }

        public void setStringArray(final String[] stringArray) {
            this.stringArray = stringArray;
        }

        public List<?> getNullElemList() {
            return nullElemList;
        }

        public void setNullElemList(final List<?> nullElemList) {
            this.nullElemList = nullElemList;
        }

        public List<Object> getObjectList() {
            return objectList;
        }

        public void setObjectList(final List<Object> objectList) {
            this.objectList = objectList;
        }

        public Object[] getObjectArray() {
            return objectArray;
        }

        public void setObjectArray(final Object[] objectArray) {
            this.objectArray = objectArray;
        }
    }

    public static class MergeEdgeParent {
        @Id
        private long id;
        private Array ownedArr;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Array getOwnedArr() {
            return ownedArr;
        }

        public void setOwnedArr(final Array ownedArr) {
            this.ownedArr = ownedArr;
        }
    }

    public static class MergeLeaf {
        @Id
        private long id;
        private Array data;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Array getData() {
            return data;
        }

        public void setData(final Array data) {
            this.data = data;
        }
    }

    public static class MergeNestedChild {
        @Id
        private long id;
        private List<MergeLeaf> leaves;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<MergeLeaf> getLeaves() {
            return leaves;
        }

        public void setLeaves(final List<MergeLeaf> leaves) {
            this.leaves = leaves;
        }
    }

    public static class MergeGrandParent {
        @Id
        private long id;
        private MergeNestedChild child;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public MergeNestedChild getChild() {
            return child;
        }

        public void setChild(final MergeNestedChild child) {
            this.child = child;
        }
    }

    public static class FilterFailBlobRow {
        private long id;
        private Blob payload;
        private String name;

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

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class MergeSharedHandlesEntity {
        @Id
        private long id;
        private Optional<Array> first;
        private Array second;
        private Array third;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Optional<Array> getFirst() {
            return first;
        }

        public void setFirst(final Optional<Array> first) {
            this.first = first;
        }

        public Array getSecond() {
            return second;
        }

        public void setSecond(final Array second) {
            this.second = second;
        }

        public Array getThird() {
            return third;
        }

        public void setThird(final Array third) {
            this.third = third;
        }
    }

    @Nested
    class RemainingOwnershipAndStreamPaths {

        @Test
        void mixedReadRowMapperPreservesSingleColumnShape() throws SQLException {
            final RowMapper<String> mapper = BiRowMapper.builder().get("col", (rs, i) -> rs.getString(i)).to(String.class).toRowMapper();
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData md = metaData("col");
            when(stmt.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(md);
            when(rs.next()).thenReturn(true, false);
            when(rs.getString(1)).thenReturn("ok");

            final u.Optional<String> result = new PreparedQuery(stmt).findFirst(mapper);
            assertEquals("ok", result.orElseNull());
        }

        @Test
        void openLobStreamCoversConcreteReaderInputStreamTypesAndNullStream() throws Exception {
            final Clob clob1 = mock(Clob.class);
            final Clob clob2 = mock(Clob.class);
            final Clob clob3 = mock(Clob.class);
            final Blob blob1 = mock(Blob.class);
            final Blob blob2 = mock(Blob.class);
            final Blob blob3 = mock(Blob.class);

            when(clob1.getCharacterStream()).thenReturn(new StringReader("r1"));
            when(clob2.getCharacterStream()).thenReturn(new StringReader("r2"));
            // CharArrayReader is not a StringReader so openLobStream falls through to L1371 (lambda$openLobStream$0)
            when(clob3.getCharacterStream()).thenReturn(new java.io.CharArrayReader("r3".toCharArray()));
            when(blob1.getBinaryStream()).thenReturn(new ByteArrayInputStream("b1".getBytes()));
            when(blob2.getBinaryStream()).thenReturn(new ByteArrayInputStream("b2".getBytes()));
            // BufferedInputStream is not a ByteArrayInputStream so openLobStream falls through to L1371 (lambda$openLobStream$0)
            when(blob3.getBinaryStream()).thenReturn(new BufferedInputStream(new ByteArrayInputStream("b3".getBytes())));

            final ResultSet rs = mock(ResultSet.class);
            final List<String> labels = List.of("pushbackReader", "filterReader", "stringReader", "bufferedInput", "filterInput", "byteArrayInput");
            final ResultSetMetaData md = metaData(labels.toArray(new String[0]));
            when(rs.getMetaData()).thenReturn(md);
            when(rs.next()).thenReturn(true, false);
            when(rs.getClob(1)).thenReturn(clob1);
            when(rs.getClob(2)).thenReturn(clob2);
            when(rs.getClob(3)).thenReturn(clob3);
            when(rs.getBlob(4)).thenReturn(blob1);
            when(rs.getBlob(5)).thenReturn(blob2);
            when(rs.getBlob(6)).thenReturn(blob3);

            final BiRowMapper<LobStreamTargetBean> mapper = BiRowMapper.builder()
                    .get("pushbackReader", ColumnGetter.GET_CLOB)
                    // Borrowed getters return raw StringReader / ByteArrayInputStream so openLobStream hits L1350 & L1359
                    .get("filterReader", (r, i) -> r.getClob(i))
                    .get("stringReader", ColumnGetter.GET_CLOB)
                    .get("bufferedInput", ColumnGetter.GET_BLOB)
                    .get("filterInput", (r, i) -> r.getBlob(i))
                    .get("byteArrayInput", ColumnGetter.GET_BLOB)
                    .to(LobStreamTargetBean.class);

            final List<LobStreamTargetBean> list = BiResultExtractor.toList(mapper).apply(rs, labels);
            assertEquals(1, list.size());
            final LobStreamTargetBean bean = list.get(0);
            assertTrue(bean.getPushbackReader() instanceof java.io.PushbackReader);
            assertTrue(bean.getFilterReader() instanceof java.io.FilterReader);
            assertTrue(bean.getStringReader() instanceof StringReader);
            assertTrue(bean.getBufferedInput() instanceof BufferedInputStream);
            assertTrue(bean.getFilterInput() instanceof java.io.FilterInputStream);
            assertTrue(bean.getByteArrayInput() instanceof ByteArrayInputStream);
            assertEquals('r', bean.getStringReader().read());
            assertEquals('b', bean.getByteArrayInput().read());
            bean.getPushbackReader().close();
            bean.getFilterReader().close();
            bean.getBufferedInput().close();
            bean.getFilterInput().close();
            verify(clob3).free();
            verify(blob3).free();

            // Null stream from a borrowed Clob inside an active BatchProjection exercises L1286 (row != null && stream == null)
            final Clob nullStreamClob = mock(Clob.class);
            when(nullStreamClob.getCharacterStream()).thenReturn(null);
            final ResultSet rsNull = mock(ResultSet.class);
            when(rsNull.getLong(1)).thenReturn(1L);
            when(rsNull.getClob(2)).thenReturn(nullStreamClob);

            final var beanInfo = ParserUtil.getBeanInfo(LobStreamTargetBean.class);
            try (var handles = new BatchProjection.Handles();
                 var scope = new BatchProjection(null, beanInfo, new PropInfo[] { beanInfo.getPropInfo("id") }, handles)) {
                final LobStreamTargetBean row = BiRowMapper.builder()
                        .get("pushbackReader", (r, i) -> r.getClob(i))
                        .to(LobStreamTargetBean.class)
                        .apply(rsNull, List.of("id", "pushbackReader"));
                assertEquals(1L, row.getId());
                assertEquals(null, row.getPushbackReader());
                handles.capture(scope, List.of(row));
                handles.deliver(List.of(row));
            }
        }

        @Test
        void setBeanPropertyContainerAndArrayLocatorWrappingBranches() throws SQLException {
            // Clob -> List<String> (element not assignable from Clob) & NullElementListHandleType (element == null)
            final Clob clobForStringList = mock(Clob.class);
            when(clobForStringList.length()).thenReturn(2L);
            when(clobForStringList.getSubString(1L, 2)).thenReturn("hi");
            final Clob clobForNullElem = mock(Clob.class);

            final ResultSet rs1 = mock(ResultSet.class);
            when(rs1.getClob(1)).thenReturn(clobForStringList);
            when(rs1.getClob(2)).thenReturn(clobForNullElem);
            final BiRowMapper<ContainerLocatorBean> mapper1 = BiRowMapper.builder()
                    .get("stringList", ColumnGetter.GET_CLOB)
                    .get("nullElemList", ColumnGetter.GET_CLOB)
                    .to(ContainerLocatorBean.class);
            final ContainerLocatorBean b1 = mapper1.apply(rs1, List.of("stringList", "nullElemList"));
            assertEquals(List.of("hi"), b1.getStringList());
            verify(clobForStringList).free();

            // Blob -> List<Object> and Object[] (wrapped locator == value)
            final Blob blobForList = mock(Blob.class);
            final Blob blobForArr = mock(Blob.class);
            final ResultSet rs2 = mock(ResultSet.class);
            when(rs2.getBlob(1)).thenReturn(blobForList);
            when(rs2.getBlob(2)).thenReturn(blobForArr);
            final BiRowMapper<ContainerLocatorBean> mapper2 = BiRowMapper.builder()
                    .get("objectList", ColumnGetter.GET_BLOB)
                    .get("objectArray", ColumnGetter.GET_BLOB)
                    .to(ContainerLocatorBean.class);
            final ContainerLocatorBean b2 = mapper2.apply(rs2, List.of("objectList", "objectArray"));
            assertSame(blobForList, b2.getObjectList().get(0));
            assertSame(blobForArr, b2.getObjectArray()[0]);
            verify(blobForList, never()).free();
            verify(blobForArr, never()).free();

            // 2-element SQLXML -> List<String> (size != 1) and String[] (length != 1)
            final SQLXML twoElemListXml = mock(SQLXML.class);
            when(twoElemListXml.getString()).thenReturn("[\"a\",\"b\"]");
            final SQLXML twoElemArrXml = mock(SQLXML.class);
            when(twoElemArrXml.getString()).thenReturn("[\"c\",\"d\"]");
            final ResultSet rs3 = mock(ResultSet.class);
            when(rs3.getSQLXML(1)).thenReturn(twoElemListXml);
            when(rs3.getSQLXML(2)).thenReturn(twoElemArrXml);
            final ColumnGetter<SQLXML> xmlGetter = ColumnGetter.forType(SQLXML.class);
            final BiRowMapper<ContainerLocatorBean> mapper3 = BiRowMapper.builder()
                    .get("stringList", xmlGetter)
                    .get("stringArray", xmlGetter)
                    .to(ContainerLocatorBean.class);
            final ContainerLocatorBean b3 = mapper3.apply(rs3, List.of("stringList", "stringArray"));
            assertEquals(List.of("a", "b"), b3.getStringList());
            assertArrayEquals(new String[] { "c", "d" }, b3.getStringArray());
            verify(twoElemListXml).free();
            verify(twoElemArrXml).free();

            // 1-element SQLXML -> List<String> (size == 1, elem != value) and String[] (length == 1, arr[0] != value)
            final SQLXML oneElemListXml = mock(SQLXML.class);
            when(oneElemListXml.getString()).thenReturn("[\"only1\"]");
            final SQLXML oneElemArrXml = mock(SQLXML.class);
            when(oneElemArrXml.getString()).thenReturn("[\"only2\"]");
            final ResultSet rs4 = mock(ResultSet.class);
            when(rs4.getSQLXML(1)).thenReturn(oneElemListXml);
            when(rs4.getSQLXML(2)).thenReturn(oneElemArrXml);
            final BiRowMapper<ContainerLocatorBean> mapper4 = BiRowMapper.builder()
                    .get("stringList", xmlGetter)
                    .get("stringArray", xmlGetter)
                    .to(ContainerLocatorBean.class);
            final ContainerLocatorBean b4 = mapper4.apply(rs4, List.of("stringList", "stringArray"));
            assertEquals(List.of("only1"), b4.getStringList());
            assertArrayEquals(new String[] { "only2" }, b4.getStringArray());
            verify(oneElemListXml).free();
            verify(oneElemArrXml).free();
        }

        @Test
        void canLendHandleRecognizesFinalHandleSubclassesAndReleasePartialRowRespectsLendingFlags() throws SQLException {
            final List<String> allLabels = List.of("rs", "blob", "clob", "arr", "ownedBlob", "text");
            final RowExtractor extractor = RowExtractor.forType(FinalHandleSubtypesRow.class, allLabels);
            final FinalResultSet finalRs = new FinalResultSet();
            final FinalBlob finalBlob = new FinalBlob(new byte[] { 1 });
            final FinalClob finalClob = new FinalClob(new char[] { 'a' });
            final Array backing = mock(Array.class);
            when(backing.getBaseType()).thenReturn(java.sql.Types.VARCHAR);
            when(backing.getBaseTypeName()).thenReturn("VARCHAR");
            when(backing.getArray()).thenReturn(new Object[] { "x" });
            final FinalArray finalArr = new FinalArray(backing);
            final Blob ownedBlob = mock(Blob.class);

            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn(finalRs);
            when(rs.getBlob(2)).thenReturn(finalBlob);
            when(rs.getClob(3)).thenReturn(finalClob);
            when(rs.getArray(4)).thenReturn(finalArr);
            when(rs.getBlob(5)).thenReturn(ownedBlob);
            when(rs.getString(6)).thenReturn("ok");

            final Object[] values = new Object[6];
            extractor.accept(rs, values);
            assertSame(finalRs, values[0]);
            assertSame(finalBlob, values[1]);
            assertSame(finalClob, values[2]);
            assertSame(finalArr, values[3]);
            assertSame(ownedBlob, values[4]);
            assertEquals("ok", values[5]);

            // releasePartialRow with pending != null && lending != null && lending[i] == true (ArrayStoreException on String[])
            final RowExtractor lendingFirst = RowExtractor.forType(FinalHandleSubtypesRow.class, List.of("blob", "ownedBlob"));
            final ResultSet rsLendFail = mock(ResultSet.class);
            final FinalBlob lentPending = new FinalBlob(new byte[] { 2 });
            when(rsLendFail.getBlob(1)).thenReturn(lentPending);
            assertThrows(ArrayStoreException.class, () -> lendingFirst.accept(rsLendFail, new String[2]));
            assertEquals(1L, lentPending.length());

            // releasePartialRow with pending != null && lending != null && !lending[i] == true (lending[0] null, owned[1] rejected by String[])
            final ResultSet rsOwnedFail = mock(ResultSet.class);
            final Blob ownedPending = mock(Blob.class);
            when(rsOwnedFail.getBlob(1)).thenReturn(null);
            when(rsOwnedFail.getBlob(2)).thenReturn(ownedPending);
            assertThrows(ArrayStoreException.class, () -> lendingFirst.accept(rsOwnedFail, new String[2]));
            verify(ownedPending).free();
        }

        @Test
        void biRowMapperToMapWithOwnedRowExtractorReleasesPartialRowOnFailure() throws SQLException {
            final SQLException boom = new SQLException("owned extractor boom");
            final Blob blob = mock(Blob.class);
            final Jdbc.OwnedRowExtractor owned = (rs, out) -> {
                out[0] = rs.getBlob(1);
                throw boom;
            };

            final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(owned);
            assertTrue(mapper instanceof Jdbc.OwnedRowMapper<?>);

            final ResultSet rs = mock(ResultSet.class);
            when(rs.getBlob(1)).thenReturn(blob);
            assertSame(boom, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b"))));
            verify(blob).free();
        }

        @Test
        void mergedEntitiesHandlePathsAndRetainedHandleWalkEdgeCases() throws SQLException {
            // Case A: unmatched handle columns ("extra", "extra.") exercise L3090 and L3106-3107
            final Array kept = mock(Array.class);
            final Array unmatched1 = mock(Array.class);
            final Array unmatched2 = mock(Array.class);

            final ResultSet rsA = mock(ResultSet.class);
            final ResultSetMetaData mdA = metaData("id", "extra", "extra.", "ownedArr");
            when(rsA.getMetaData()).thenReturn(mdA);
            when(rsA.next()).thenReturn(true, false);
            when(rsA.getLong(1)).thenReturn(1L);
            when(rsA.getObject(2)).thenReturn(unmatched1);
            when(rsA.getObject(3)).thenReturn(unmatched2);
            when(rsA.getArray(4)).thenReturn(kept);

            final List<MergeEdgeParent> mergedA = ResultExtractor.toMergedList(MergeEdgeParent.class).apply(rsA);
            assertEquals(1, mergedA.size());
            assertSame(kept, mergedA.get(0).getOwnedArr());
            verify(kept, never()).free();
            verify(unmatched1).free();
            verify(unmatched2).free();

            // Case B: top-level (start == 0) AND 2-level (start > 0) singular-to-plural inference (L3100)
            final Array topLeafArr = mock(Array.class);
            final ResultSet rsTop = mock(ResultSet.class);
            final ResultSetMetaData mdTop = metaData("id", "leave.id", "leave.data");
            when(rsTop.getMetaData()).thenReturn(mdTop);
            when(rsTop.next()).thenReturn(true, false);
            when(rsTop.getLong(1)).thenReturn(10L);
            when(rsTop.getLong(2)).thenReturn(100L);
            when(rsTop.getArray(3)).thenReturn(topLeafArr);

            final List<MergeNestedChild> mergedTop = ResultExtractor.toMergedList(MergeNestedChild.class).apply(rsTop);
            assertEquals(1, mergedTop.size());
            assertSame(topLeafArr, mergedTop.get(0).getLeaves().get(0).getData());
            verify(topLeafArr, never()).free();

            final Array leafArr = mock(Array.class);
            final ResultSet rsB = mock(ResultSet.class);
            final ResultSetMetaData mdB = metaData("id", "child.id", "child.leave.id", "child.leave.data");
            when(rsB.getMetaData()).thenReturn(mdB);
            when(rsB.next()).thenReturn(true, false);
            when(rsB.getLong(1)).thenReturn(1L);
            when(rsB.getLong(2)).thenReturn(10L);
            when(rsB.getLong(3)).thenReturn(100L);
            when(rsB.getArray(4)).thenReturn(leafArr);

            final List<MergeGrandParent> mergedB = ResultExtractor.toMergedList(MergeGrandParent.class).apply(rsB);
            assertEquals(1, mergedB.size());
            assertSame(leafArr, mergedB.get(0).getChild().getLeaves().get(0).getData());
            verify(leafArr, never()).free();

            // Case C: Optional.empty() (L3125 value==null) and unmerged.isEmpty() at entry (L3121)
            final Array shared1 = mock(Array.class);
            final ResultSet rsC = mock(ResultSet.class);
            final ResultSetMetaData mdC = metaData("id", "first", "second");
            when(rsC.getMetaData()).thenReturn(mdC);
            when(rsC.next()).thenReturn(true, true, false);
            when(rsC.getLong(1)).thenReturn(1L, 2L);
            when(rsC.getArray(2)).thenReturn(null, shared1);
            when(rsC.getArray(3)).thenReturn(shared1, (Array) null);

            final List<MergeSharedHandlesEntity> mergedC = ResultExtractor.toMergedList(MergeSharedHandlesEntity.class).apply(rsC);
            assertEquals(2, mergedC.size());
            assertTrue(mergedC.get(0).getFirst().isEmpty());
            assertSame(shared1, mergedC.get(0).getSecond());
            verify(shared1, never()).free();

            // Case D: two handle properties sharing the same handle so unmerged becomes empty mid-loop (L3131-3132)
            final Array shared2 = mock(Array.class);
            final ResultSet rsD = mock(ResultSet.class);
            final ResultSetMetaData mdD = metaData("id", "first", "second");
            when(rsD.getMetaData()).thenReturn(mdD);
            when(rsD.next()).thenReturn(true, false);
            when(rsD.getLong(1)).thenReturn(1L);
            when(rsD.getArray(2)).thenReturn(shared2);
            when(rsD.getArray(3)).thenReturn(shared2);

            final List<MergeSharedHandlesEntity> mergedD = ResultExtractor.toMergedList(MergeSharedHandlesEntity.class).apply(rsD);
            assertEquals(1, mergedD.size());
            assertSame(shared2, mergedD.get(0).getFirst().orElseThrow());
            assertSame(shared2, mergedD.get(0).getSecond());
            verify(shared2, never()).free();

            // Case E: three properties referencing the same handle while an extra unmatched handle keeps unmerged non-empty (L3125 visited.put != null)
            final Array shared3 = mock(Array.class);
            final Array extraUnmerged = mock(Array.class);
            final ResultSet rsE = mock(ResultSet.class);
            final ResultSetMetaData mdE = metaData("id", "first", "second", "third", "extra");
            when(rsE.getMetaData()).thenReturn(mdE);
            when(rsE.next()).thenReturn(true, false);
            when(rsE.getLong(1)).thenReturn(1L);
            when(rsE.getArray(2)).thenReturn(shared3);
            when(rsE.getArray(3)).thenReturn(shared3);
            when(rsE.getArray(4)).thenReturn(shared3);
            when(rsE.getObject(5)).thenReturn(extraUnmerged);

            final List<MergeSharedHandlesEntity> mergedE = ResultExtractor.toMergedList(MergeSharedHandlesEntity.class).apply(rsE);
            assertEquals(1, mergedE.size());
            assertSame(shared3, mergedE.get(0).getThird());
            verify(shared3, never()).free();
            verify(extraUnmerged).free();
        }

        @Test
        void setDuplicatesStandaloneListCleanupMapCaptureAndFilteredMapBranches() throws SQLException {
            // L4355: Set with duplicate non-handle ("dup") and duplicate handle (same Array instance)
            final Array dupArr = mock(Array.class);
            final ResultSet rsSet = mock(ResultSet.class);
            final ResultSetMetaData mdSet = metaData("a", "b", "c", "d");
            when(rsSet.getMetaData()).thenReturn(mdSet);
            when(rsSet.getObject(1)).thenReturn("dup");
            when(rsSet.getObject(2)).thenReturn("dup");
            when(rsSet.getObject(3)).thenReturn(dupArr);
            when(rsSet.getObject(4)).thenReturn(dupArr);
            final Set<?> setRow = RowMapper.toCollection(ColumnGetter.GET_OBJECT, HashSet::new).apply(rsSet);
            assertEquals(Set.of("dup", dupArr), setRow);
            verify(dupArr, never()).free();

            // L5709-5710: BiRowMapper.readListRow standalone with borrowed handle (collection == null && cleanup != null)
            final Array borrowedArr = mock(Array.class);
            final ResultSet rsList = mock(ResultSet.class);
            final List<?> listRow = BiRowMapper.builder().get("a", (rs, i) -> borrowedArr).to(List.class).apply(rsList, List.of("a"));
            assertEquals(List.of(borrowedArr), listRow);
            verify(borrowedArr, never()).free();

            // L5754-5755: BiRowMapper.fillMapRow with capture != null && getters != null via AbstractQuery.extractResults (ResultCapture active)
            final ResultSet rsMap = mock(ResultSet.class);
            final ResultSetMetaData mdMap = metaData("a");
            when(rsMap.getMetaData()).thenReturn(mdMap);
            when(rsMap.next()).thenReturn(true, false);
            when(rsMap.getString(1)).thenReturn("v1");
            @SuppressWarnings("rawtypes")
            final List<List<Map>> mapResults = AbstractQuery
                    .extractResults(Stream.of(rsMap), BiResultExtractor.toList(BiRowMapper.builder().get("a", ColumnGetter.GET_STRING).to(Map.class)))
                    .toList();
            assertEquals(List.of(List.of(Map.of("a", "v1"))), mapResults);

            // L6073: owned empty map with duplicate key and identical handle (oldHandle == pendingHandle)
            final Array sameArr = mock(Array.class);
            final ResultSet rsDupKey = mock(ResultSet.class);
            when(rsDupKey.getObject(1)).thenReturn(sameArr);
            when(rsDupKey.getObject(2)).thenReturn(sameArr);
            final Map<String, Object> dupKeyMap = BiRowMapper.toMap((k, v) -> true, HashMap::new).apply(rsDupKey, List.of("a", "a"));
            assertSame(sameArr, dupKeyMap.get("a"));
            verify(sameArr, never()).free();

            // L6074: pre-populated (!owned) map covering non-handle old, same-handle old, different-handle old, and absent key
            final Array preSame = mock(Array.class);
            final Array preDiff = mock(Array.class);
            final ResultSet rsPre = mock(ResultSet.class);
            when(rsPre.getObject(1)).thenReturn("newStr");
            when(rsPre.getObject(2)).thenReturn(preSame);
            when(rsPre.getObject(3)).thenReturn("replaced");
            when(rsPre.getObject(4)).thenReturn("freshVal");
            final Map<String, Object> prePopulated = new HashMap<>();
            prePopulated.put("str", "oldStr");
            prePopulated.put("same", preSame);
            prePopulated.put("diff", preDiff);
            final Map<String, Object> outPre = BiRowMapper.toMap((k, v) -> true, size -> prePopulated).apply(rsPre, List.of("str", "same", "diff", "fresh"));
            assertEquals("newStr", outPre.get("str"));
            assertSame(preSame, outPre.get("same"));
            assertEquals("replaced", outPre.get("diff"));
            assertEquals("freshVal", outPre.get("fresh"));
            verify(preSame, never()).free();
            verify(preDiff, never()).free();

            // L6097: fillFilteredMapRow catch block with values != null containing both non-handle and handle
            final Blob extractedBlob = mock(Blob.class);
            final ResultSet rsFilterFail = mock(ResultSet.class);
            when(rsFilterFail.getLong(1)).thenReturn(1L);
            when(rsFilterFail.getBlob(2)).thenReturn(extractedBlob);
            when(rsFilterFail.getString(3)).thenReturn("n");
            final IllegalStateException filterBoom = new IllegalStateException("filter boom");
            final BiRowMapper<Map<String, Object>> failingMap = BiRowMapper
                    .toMap(RowExtractor.forType(FilterFailBlobRow.class, List.of("id", "payload", "name")), (k, v) -> {
                        throw filterBoom;
                    }, HashMap::new);
            assertSame(filterBoom, assertThrows(IllegalStateException.class, () -> failingMap.apply(rsFilterFail, List.of("id", "payload", "name"))));
            verify(extractedBlob).free();
        }
    }
}
