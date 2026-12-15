package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EnumType;

class DaoUtilTypedParameterTest extends TestBase {

    public static class Row {
        private Long id;
        private String code;
        private byte[] data;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public byte[] getData() {
            return data;
        }

        public void setData(final byte[] data) {
            this.data = data;
        }
    }

    public static class SubRow extends Row {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    private static PropInfo prop(final String name) {
        return ParserUtil.getBeanInfo(Row.class).getPropInfo(name);
    }

    public enum Code {
        FIRST, SECOND
    }

    public record OrdinalKey(Long id, @Type(enumerated = EnumType.ORDINAL) Code code) {
    }

    public record NameKey(Long id, Code code) {
    }

    public record AnotherNameKey(Long id, Code code) {
    }

    @Test
    void distinctCompositeKeysCompareTheBindingAsWellAsTheJavaValue() throws SQLException {
        final OrdinalKey byOrdinal = new OrdinalKey(4L, Code.SECOND);
        final NameKey byName = new NameKey(4L, Code.SECOND);
        final AnotherNameKey sameName = new AnotherNameKey(4L, Code.SECOND);
        final DaoUtil.LookupIds keys = DaoUtil.distinctIds(List.of(byOrdinal, byName, byOrdinal, sameName), List.of("id", "code"),
                ParserUtil.getBeanInfo(Row.class));
        assertEquals(2, keys.size());

        final List<Object> params = keys.condition(0, 2).parameters();
        assertEquals(4, params.size());
        assertNotEquals(params.get(1), params.get(3));

        // Inspect what actually reaches JDBC. Both records hold the very same enum instance.
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             PreparedStatement stmt = connection.prepareStatement("SELECT ?, ?")) {
            ((DaoUtil.TypedParameter) params.get(1)).setTo(stmt, 1);
            ((DaoUtil.TypedParameter) params.get(3)).setTo(stmt, 2);
            try (ResultSet rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getObject(1));
                assertEquals("SECOND", rs.getObject(2));
            }
        }
    }

    // Two conditions over equal array contents (e.g. DAO cache keys) must compare equal: the arrays are distinct instances.
    @Test
    void equalByteArrayContentIsEqualWithTheSameHashAndString() {
        final Object a = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));
        final Object b = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));

        assertTrue(a instanceof DaoUtil.TypedParameter);
        assertEquals(a, b);
        assertEquals(b, a);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(a.toString(), b.toString());
        // Deep: the content, not the array identity ("[B@1a2b3c"), as String.valueOf rendered it.
        assertEquals(Arrays.toString(new byte[] { 1, 2, 3 }), a.toString());
    }

    @Test
    void differentByteArrayContentIsNotEqual() {
        final Object a = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));
        final Object b = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 4 }, prop("data"));

        assertNotEquals(a, b);
        assertNotEquals(a.toString(), b.toString());
    }

    @Test
    void scalarNullAndTypeAwareEquality() {
        final Object one = DaoUtil.TypedParameter.of(1L, prop("id"));

        assertEquals(one, DaoUtil.TypedParameter.of(1L, prop("id")));
        assertEquals(one.hashCode(), DaoUtil.TypedParameter.of(1L, prop("id")).hashCode());
        assertEquals("1", one.toString());
        assertNotEquals(one, DaoUtil.TypedParameter.of(2L, prop("id")));
        assertNotEquals(one, 1L); // not the bare value
        assertFalse(one.equals(null));
        assertEquals(one, one);

        final Object nullId = DaoUtil.TypedParameter.of(null, prop("id"));
        final Object nullCode = DaoUtil.TypedParameter.of(null, prop("code"));

        assertEquals(nullId, DaoUtil.TypedParameter.of(null, prop("id")));
        assertEquals(nullId.hashCode(), DaoUtil.TypedParameter.of(null, prop("id")).hashCode());
        assertEquals("null", nullId.toString());
        // The same value bound with another property type is another parameter.
        assertNotEquals(nullId, nullCode);
    }

    @Test
    void valueOfAnotherClassIsNotWrapped() {
        assertSame("x", DaoUtil.TypedParameter.of("x", prop("id")));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.TypedParameter.of(1L, null));
    }

    @Test
    void isJoinEntityDeleteOps() {
        assertTrue(DaoUtil.isJoinEntityDeleteOps(JoinEntityDeleteOps.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(JoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(CrudJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(UncheckedJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(UncheckedCrudJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(JoinEntityReadOps.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(ReadOnlyJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(ReadOnlyCrudJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(UncheckedReadOnlyJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(CrudDao.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(Object.class));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityDeleteOps(null));
    }

    @Test
    void upsertBindsEachMatchPropertyOnceAcrossAliases() {
        final Row row = new Row();
        row.setCode("first");
        row.setId(7L);
        final LinkedHashSet<String> matched = new LinkedHashSet<>();

        final Condition condition = DaoUtil.typedAllEqual(row, List.of("CODE", "id", "code", "id"), Row.class, matched);

        assertEquals(List.of("code", "id"), List.copyOf(matched));
        assertEquals(List.of("first", 7L), condition.parameters().stream().map(parameter -> ((DaoUtil.TypedParameter) parameter).value()).toList());
    }

    // The three-argument form resolves the names against the given (DAO entity) class: a lenient spelling is canonicalized,
    // an inherited property is read from a subclass instance, and a property only the subclass declares is rejected.
    @Test
    void typedAllEqualResolvesAgainstTheTargetEntityClass() {
        final SubRow entity = new SubRow();
        entity.setCode("c1");
        entity.setExtra("e1");

        final Condition cond = DaoUtil.typedAllEqual(entity, List.of("CODE"), Row.class);
        assertTrue(cond.toString().contains("code"), cond.toString());
        assertEquals("c1", ((DaoUtil.TypedParameter) cond.parameters().get(0)).value());

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> DaoUtil.typedAllEqual(entity, List.of("extra"), Row.class));
        assertTrue(failure.getMessage().contains("extra"), failure.getMessage());

        // Without a target class, the entity's own class decides.
        assertEquals("e1", ((DaoUtil.TypedParameter) DaoUtil.typedAllEqual(entity, List.of("extra"), null).parameters().get(0)).value());

        final BeanInfo rowInfo = ParserUtil.getBeanInfo(Row.class);
        assertTrue(rowInfo.getPropInfo("extra") == null);
    }

    // Properties that may hold a stream: declared Object, declared with an interface a stream implements (their type is an
    // instance of the built-in ObjectType other than the one of Object.class), declared Object with a custom @Type, and
    // declared InputStream.
    public static class StreamRow {
        static {
            TypeFactory.registerType(new EncodedObjectType());
        }

        private Object payload;
        private Closeable resource;
        private Readable text;
        private Object encoded;
        private InputStream stream;

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }

        public Closeable getResource() {
            return resource;
        }

        public void setResource(final Closeable resource) {
            this.resource = resource;
        }

        public Readable getText() {
            return text;
        }

        public void setText(final Readable text) {
            this.text = text;
        }

        @com.landawn.abacus.annotation.Type(name = "DaoUtilTypedParameterEncodedObject")
        public Object getEncoded() {
            return encoded;
        }

        public void setEncoded(final Object encoded) {
            this.encoded = encoded;
        }

        public InputStream getStream() {
            return stream;
        }

        public void setStream(final InputStream stream) {
            this.stream = stream;
        }
    }

    private static final class EncodedObjectType extends AbstractType<Object> {
        EncodedObjectType() {
            super("DaoUtilTypedParameterEncodedObject");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : "encoded:" + x.getClass().getSimpleName();
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final Object x) throws SQLException {
            stmt.setString(columnIndex, stringOf(x));
        }
    }

    private static PropInfo streamProp(final String name) {
        return ParserUtil.getBeanInfo(StreamRow.class).getPropInfo(name);
    }

    private static PreparedStatement bind(final Object parameter) throws SQLException {
        assertTrue(parameter instanceof DaoUtil.TypedParameter, String.valueOf(parameter));

        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        ((DaoUtil.TypedParameter) parameter).setTo(stmt, 3);
        return stmt;
    }

    // An InputStream/Reader given for a property of the built-in ObjectType is bound as a stream. The rule recognizes the
    // ObjectType class: a property declared Closeable or Readable has an ObjectType instance of its own (not the one of
    // Object.class the rule used to compare with), so its stream was wrapped with that ObjectType and bound with setObject.
    @Test
    void streamOfABuiltInObjectTypedPropertyIsBoundAsAStream() throws SQLException {
        final PropInfo objectProp = streamProp("payload");
        final PropInfo closeableProp = streamProp("resource");
        final PropInfo readableProp = streamProp("text");

        assertSame(ObjectType.class, objectProp.dbType.getClass());
        assertSame(ObjectType.class, closeableProp.dbType.getClass());
        assertSame(ObjectType.class, readableProp.dbType.getClass());
        assertNotSame(objectProp.dbType, closeableProp.dbType);
        assertNotSame(objectProp.dbType, readableProp.dbType);

        final InputStream in = new ByteArrayInputStream(new byte[] { 1, 2 });
        // A runtime class of its own (anonymous): bound with the shared InputStream type, not a type of that class.
        final InputStream anonymousIn = new InputStream() {
            @Override
            public int read() {
                return -1;
            }
        };
        final Reader reader = new StringReader("text");

        for (final PropInfo propInfo : List.of(objectProp, closeableProp)) {
            for (final InputStream stream : List.of(in, anonymousIn)) {
                final Object parameter = DaoUtil.TypedParameter.of(stream, propInfo);
                final PreparedStatement stmt = bind(parameter);

                assertSame(stream, ((DaoUtil.TypedParameter) parameter).value(), propInfo.name);
                Mockito.verify(stmt).setBinaryStream(3, stream);
                Mockito.verifyNoMoreInteractions(stmt);
            }
        }

        for (final PropInfo propInfo : List.of(objectProp, closeableProp, readableProp)) {
            final Object parameter = DaoUtil.TypedParameter.of(reader, propInfo);
            final PreparedStatement stmt = bind(parameter);

            assertSame(reader, ((DaoUtil.TypedParameter) parameter).value(), propInfo.name);
            Mockito.verify(stmt).setCharacterStream(3, reader);
            Mockito.verifyNoMoreInteractions(stmt);
        }

        // One shared stream type whatever the property: the same stream wrapped for two properties is the same parameter.
        assertEquals(DaoUtil.TypedParameter.of(in, objectProp), DaoUtil.TypedParameter.of(in, closeableProp));
        assertEquals(DaoUtil.TypedParameter.of(reader, objectProp), DaoUtil.TypedParameter.of(reader, readableProp));
        assertNotEquals(DaoUtil.TypedParameter.of(in, objectProp), DaoUtil.TypedParameter.of("plain", objectProp));
    }

    // Only streams: any other value of such a property, and null, keep the ObjectType binding of the property.
    @Test
    void otherValueOfABuiltInObjectTypedPropertyKeepsTheObjectBinding() throws SQLException {
        final PreparedStatement stmt = bind(DaoUtil.TypedParameter.of("plain", streamProp("payload")));

        Mockito.verify(stmt).setObject(3, "plain");
        Mockito.verify(stmt, Mockito.never()).setBinaryStream(ArgumentMatchers.anyInt(), ArgumentMatchers.any(InputStream.class));
        Mockito.verify(stmt, Mockito.never()).setCharacterStream(ArgumentMatchers.anyInt(), ArgumentMatchers.any(Reader.class));

        assertTrue(DaoUtil.TypedParameter.of(null, streamProp("payload")) instanceof DaoUtil.TypedParameter);
        assertTrue(DaoUtil.TypedParameter.of(null, streamProp("resource")) instanceof DaoUtil.TypedParameter);
    }

    // A custom @Type declared for an Object property is another type class: it keeps its own conversion, also for a stream.
    @Test
    void streamOfAPropertyWithACustomTypeKeepsTheCustomBinding() throws SQLException {
        final PropInfo encodedProp = streamProp("encoded");
        assertSame(EncodedObjectType.class, encodedProp.dbType.getClass());

        final InputStream in = new ByteArrayInputStream(new byte[] { 1 });
        PreparedStatement stmt = bind(DaoUtil.TypedParameter.of(in, encodedProp));

        Mockito.verify(stmt).setString(3, "encoded:ByteArrayInputStream");
        Mockito.verifyNoMoreInteractions(stmt);

        stmt = bind(DaoUtil.TypedParameter.of(new StringReader("x"), encodedProp));

        Mockito.verify(stmt).setString(3, "encoded:StringReader");
        Mockito.verifyNoMoreInteractions(stmt);
    }

    // A property declared InputStream is bound with its own (stream) type, as before.
    @Test
    void streamOfAStreamTypedPropertyIsBoundWithThePropertyType() throws SQLException {
        final InputStream in = new ByteArrayInputStream(new byte[] { 1 });
        final PreparedStatement stmt = bind(DaoUtil.TypedParameter.of(in, streamProp("stream")));

        Mockito.verify(stmt).setBinaryStream(3, in);
        Mockito.verifyNoMoreInteractions(stmt);
    }
}
