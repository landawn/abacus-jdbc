package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Struct;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.Jdbc.UnwrappedParameter;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.JdkOptionalType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.u;

import lombok.Data;

class JdbcParameterBindingTest extends JdbcTestSupport {

    @SuppressWarnings("unused")
    private Optional<String> jdkOptionalString;
    @SuppressWarnings("unused")
    private u.Optional<String> abacusOptionalString;
    @SuppressWarnings("unused")
    private u.Nullable<String> nullableString;
    @SuppressWarnings("unused")
    private Holder<String> holderString;
    @SuppressWarnings("unused")
    private Optional<Object> jdkOptionalObject;
    @SuppressWarnings("unused")
    private Optional<LocalDate> jdkOptionalLocalDate;
    @SuppressWarnings("unused")
    private Optional<LocalDateTime> jdkOptionalLocalDateTime;
    @SuppressWarnings("unused")
    private Holder<u.Nullable<u.Optional<Object>>> nestedObjectHolder;
    @SuppressWarnings("unused")
    private Holder<u.Nullable<u.Optional<Instant>>> nestedInstantHolder;

    private Type<Object> fieldType(final String fieldName) throws ReflectiveOperationException {
        return Type.of(getClass().getDeclaredField(fieldName).getGenericType());
    }

    public record Payload(Object content, Closeable stream) {
    }

    enum JdbcValue {
        XML(SQLXML.class, "setSQLXML"),
        ARRAY(Array.class, "setArray"),
        REF(Ref.class, "setRef"),
        ROW_ID(RowId.class, "setRowId"),
        STRUCT(Struct.class, "setObject");

        final Class<?> type;
        final String setter;

        JdbcValue(final Class<?> type, final String setter) {
            this.type = type;
            this.setter = setter;
        }

        void verifyIndex(final PreparedStatement statement, final int index, final Object value) throws Exception {
            PreparedStatement.class.getMethod(setter, int.class, this == STRUCT ? Object.class : type).invoke(verify(statement), index, value);
        }
    }

    // Built-in holder unwrapping & typed parameter setters

    @Test
    void optionalWithoutElementMetadataKeepsItsDeclaredBinderAndValue() {
        final JdkOptionalType<?> type = mock(JdkOptionalType.class);
        final Optional<String> value = Optional.of("one");

        final Jdbc.UnwrappedParameter result = Jdbc.unwrapBuiltInHolder(value, type);

        assertSame(type, result.type());
        assertSame(value, result.value());
    }

    @Test
    void optionalWithObjectElementTypeUnwrapsAnOrdinaryValueWithoutChangingItsType() {
        final Type<?> type = Type.of("java.util.Optional<Object>");
        final Object value = new Object();

        final Jdbc.UnwrappedParameter result = Jdbc.unwrapBuiltInHolder(Optional.of(value), type);

        assertSame(Type.of(Object.class), result.type());
        assertSame(value, result.value());
    }

    @Test
    void unwrapBuiltInHolderMatchesOnlyDeclaredWrapperAndUpgradesStreams() throws Exception {
        final Type<Object> jdkOptType = fieldType("jdkOptionalString");
        final Type<Object> abacusOptType = fieldType("abacusOptionalString");
        final Type<Object> nullableType = fieldType("nullableString");
        final Type<Object> holderType = fieldType("holderString");

        final UnwrappedParameter unwrappedJdk = Jdbc.unwrapBuiltInHolder(Optional.of("a"), jdkOptType);
        assertEquals("a", unwrappedJdk.value());
        assertSame(N.typeOf(String.class), unwrappedJdk.type());

        final UnwrappedParameter unwrappedAbacus = Jdbc.unwrapBuiltInHolder(u.Optional.of("b"), abacusOptType);
        assertEquals("b", unwrappedAbacus.value());
        assertSame(N.typeOf(String.class), unwrappedAbacus.type());

        final UnwrappedParameter unwrappedNullable = Jdbc.unwrapBuiltInHolder(u.Nullable.of("c"), nullableType);
        assertEquals("c", unwrappedNullable.value());
        assertSame(N.typeOf(String.class), unwrappedNullable.type());

        final UnwrappedParameter unwrappedHolder = Jdbc.unwrapBuiltInHolder(Holder.of("d"), holderType);
        assertEquals("d", unwrappedHolder.value());
        assertSame(N.typeOf(String.class), unwrappedHolder.type());

        final PreparedStatement ps = mock(PreparedStatement.class);
        assertSame(abacusOptType, Jdbc.unwrapBuiltInHolder(Optional.of("wrong"), abacusOptType).type());
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, abacusOptType, Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, jdkOptType, u.Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, nullableType, Holder.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, holderType, Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, jdkOptType, "plain-string"));
        verifyNoInteractions(ps);

        final InputStream binary = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final Object nestedBinary = Holder.of(u.Nullable.of(u.Optional.of(binary)));
        final UnwrappedParameter unwrappedStream = Jdbc.unwrapBuiltInHolder(nestedBinary, fieldType("nestedObjectHolder"));
        assertSame(binary, unwrappedStream.value());
        assertTrue(JdbcUtil.usesBuiltInStreamBinding(binary, unwrappedStream.type()));
        Jdbc.setTypedParameter(ps, 1, fieldType("nestedObjectHolder"), nestedBinary);
        verify(ps).setBinaryStream(1, binary);

        final Reader text = new StringReader("hello");
        final UnwrappedParameter unwrappedReader = Jdbc.unwrapBuiltInHolder(Optional.of(text), fieldType("jdkOptionalObject"));
        assertSame(text, unwrappedReader.value());
        assertTrue(JdbcUtil.usesBuiltInStreamBinding(text, unwrappedReader.type()));
        Jdbc.setTypedParameter(ps, 2, fieldType("jdkOptionalObject"), Optional.of(text));
        verify(ps).setCharacterStream(2, text);
    }

    @Test
    void setTypedParameterAndUnwrapBuiltInHolderHandleNullType() throws Exception {
        final UnwrappedParameter unwrappedNonNull = Jdbc.unwrapBuiltInHolder("raw", null);
        assertEquals("raw", unwrappedNonNull.value());
        assertNull(unwrappedNonNull.type());

        final UnwrappedParameter unwrappedNull = Jdbc.unwrapBuiltInHolder(null, null);
        assertNull(unwrappedNull.value());
        assertNull(unwrappedNull.type());

        final Optional<String> opt = Optional.of("wrapped");
        final UnwrappedParameter unwrappedOpt = Jdbc.unwrapBuiltInHolder(opt, null);
        assertSame(opt, unwrappedOpt.value());
        assertNull(unwrappedOpt.type());

        assertFalse(Jdbc.needsHolderUnwrap("raw", null));
        assertFalse(Jdbc.needsHolderUnwrap(null, null));
        assertFalse(Jdbc.needsHolderUnwrap("raw", N.typeOf(String.class)));
        assertTrue(Jdbc.needsHolderUnwrap(opt, fieldType("jdkOptionalString")));
        assertTrue(Jdbc.needsHolderUnwrap(new ByteArrayInputStream(new byte[0]), N.typeOf(Object.class)));
        assertTrue(Jdbc.needsHolderUnwrap(new StringReader("x"), N.typeOf(Object.class)));

        final PreparedStatement ps = mock(PreparedStatement.class);
        Jdbc.setTypedParameter(ps, 1, (Type<Object>) null, "value");
        Jdbc.setTypedParameter(ps, 2, (Type<Object>) null, null);
        Jdbc.setUnwrappedTypedParameter(ps, 3, null, "direct");
        verify(ps).setObject(1, "value");
        verify(ps).setObject(2, null);
        verify(ps).setObject(3, "direct");

        final CallableStatement cs = mock(CallableStatement.class);
        Jdbc.setTypedParameter(cs, "p1", (Type<Object>) null, "value");
        Jdbc.setTypedParameter(cs, "p2", (Type<Object>) null, null);
        Jdbc.setUnwrappedTypedParameter(cs, "p3", null, "direct");
        verify(cs).setObject("p1", "value");
        verify(cs).setObject("p2", null);
        verify(cs).setObject("p3", "direct");
    }

    // ParametersSetter, BiParametersSetter, TriParametersSetter

    @Test
    public void testParametersSetterAccept() throws SQLException {
        Jdbc.ParametersSetter<PreparedStatement> setter = ps -> ps.setString(1, "test");
        assertDoesNotThrow(() -> setter.accept(mockPreparedStatement));
        verify(mockPreparedStatement).setString(1, "test");
    }

    @Test
    public void testParametersSetterDoNothing() throws SQLException {
        Jdbc.ParametersSetter<Object> setter = Jdbc.ParametersSetter.DO_NOTHING;
        assertDoesNotThrow(() -> setter.accept(mockPreparedStatement));
        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    public void testBiParametersSetterAccept() throws SQLException {
        Jdbc.BiParametersSetter<PreparedStatement, String> setter = (ps, param) -> ps.setString(1, param);
        assertDoesNotThrow(() -> setter.accept(mockPreparedStatement, "test"));
        verify(mockPreparedStatement).setString(1, "test");
    }

    @Test
    public void testBiParametersSetterDoNothing() throws SQLException {
        Jdbc.BiParametersSetter<Object, Object> setter = Jdbc.BiParametersSetter.DO_NOTHING;
        assertDoesNotThrow(() -> setter.accept(mockPreparedStatement, "param"));
        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    public void testBiParametersSetterCreateForArray() throws SQLException {
        List<String> fields = Arrays.asList("name", "age");
        Jdbc.BiParametersSetter<PreparedStatement, Object[]> setter = Jdbc.BiParametersSetter.forArray(fields, TestEntity.class);
        assertNotNull(setter);

        Object[] params = new Object[] { "John", 25 };
        assertDoesNotThrow(() -> setter.accept(mockPreparedStatement, params));

        verify(mockPreparedStatement, times(1)).setString(anyInt(), any());
        verify(mockPreparedStatement, times(1)).setInt(anyInt(), anyInt());
    }

    @Test
    public void testBiParametersSetterSnapshotsFieldNames() {
        final List<String> arrayFields = new ArrayList<>(Arrays.asList("name", "age"));
        final List<String> listFields = new ArrayList<>(Arrays.asList("name", "age"));
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> arraySetter = Jdbc.BiParametersSetter.forArray(arrayFields, TestEntity.class);
        final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> listSetter = Jdbc.BiParametersSetter.forList(listFields, TestEntity.class);
        arrayFields.set(0, "notAProperty");
        listFields.set(0, "notAProperty");

        assertDoesNotThrow(() -> arraySetter.accept(mockPreparedStatement, new Object[] { "John", 25 }));
        assertDoesNotThrow(() -> listSetter.accept(mockPreparedStatement, Arrays.asList("Jane", 30)));
    }

    @Test
    public void testBiParametersSetterCreateForArray_InvalidField() {
        List<String> fields = Arrays.asList("nonexistentField");
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiParametersSetter.forArray(fields, TestEntity.class));
    }

    @Test
    public void testBiParametersSetterForArrayRejectsMismatchedParameterCount() {
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> setter = Jdbc.BiParametersSetter.forArray(Arrays.asList("name", "age"), TestEntity.class);

        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, new Object[] { "John" }));
        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, new Object[] { "John", 25, true }));
        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, null));
    }

    @Test
    public void testBiParametersSetterCreateForList() throws SQLException {
        List<String> fields = Arrays.asList("name", "age");
        Jdbc.BiParametersSetter<PreparedStatement, List<Object>> setter = Jdbc.BiParametersSetter.forList(fields, TestEntity.class);
        assertNotNull(setter);

        List<Object> params = Arrays.asList("John", 25);
        setter.accept(mockPreparedStatement, params);

        verify(mockPreparedStatement, times(1)).setString(anyInt(), any());
        verify(mockPreparedStatement, times(1)).setInt(anyInt(), anyInt());
    }

    @Test
    public void testBiParametersSetterCreateForList_InvalidField() {
        List<String> fields = Arrays.asList("nonexistentField");
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiParametersSetter.forList(fields, TestEntity.class));
    }

    @Test
    public void testBiParametersSetterForListRejectsMismatchedParameterCount() {
        final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> setter = Jdbc.BiParametersSetter.forList(Arrays.asList("name", "age"), TestEntity.class);

        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, Arrays.asList("John")));
        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, Arrays.asList("John", 25, true)));
        assertThrows(IllegalArgumentException.class, () -> setter.accept(mockPreparedStatement, null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "linkedList" })
    void cachedPropertiesBindEachRowsStreamUsingItsCurrentType(final String source) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final List<String> fields = List.of("content", "stream");
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> setter;
        if ("array".equals(source)) {
            setter = Jdbc.BiParametersSetter.forArray(fields, Payload.class);
        } else {
            final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> listSetter = Jdbc.BiParametersSetter.forList(fields, Payload.class);
            setter = (ps, row) -> listSetter.accept(ps, "list".equals(source) ? Arrays.asList(row) : new LinkedList<>(Arrays.asList(row)));
        }

        final ByteArrayInputStream bytes = new ByteArrayInputStream(new byte[] { 1, 2 });
        final StringReader text = new StringReader("abc");
        final Closeable other = () -> {
        };
        setter.accept(stmt, new Object[] { bytes, text });
        setter.accept(stmt, new Object[] { text, bytes });
        setter.accept(stmt, new Object[] { "value", other });

        verify(stmt).setBinaryStream(1, bytes);
        verify(stmt).setCharacterStream(2, text);
        verify(stmt).setCharacterStream(1, text);
        verify(stmt).setBinaryStream(2, bytes);
        verify(stmt, never()).setObject(1, bytes);
        verify(stmt).setObject(1, "value");
        verify(stmt).setObject(2, other);
    }

    @Test
    void invalidFieldsFailEagerlyAtFactoryCreation() {
        final List<String> names = Arrays.asList("content", null);
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiParametersSetter.forArray(names, Payload.class));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiParametersSetter.forList(names, Payload.class));
    }

    @Test
    void mutatingFieldNameListAfterCreationDoesNotAffectSetters() throws SQLException {
        final List<String> arrayFields = new ArrayList<>(List.of("content", "stream"));
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> arraySetter = Jdbc.BiParametersSetter.forArray(arrayFields, Payload.class);
        arrayFields.set(0, "nonExistent");
        arrayFields.add("extra");

        final List<String> listFields = new ArrayList<>(List.of("content", "stream"));
        final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> listSetter = Jdbc.BiParametersSetter.forList(listFields, Payload.class);
        listFields.clear();

        final ByteArrayInputStream bytes = new ByteArrayInputStream(new byte[] { 1, 2 });
        final StringReader text = new StringReader("abc");

        final PreparedStatement psArray = mock(PreparedStatement.class);
        arraySetter.accept(psArray, new Object[] { bytes, text });
        verify(psArray).setBinaryStream(1, bytes);
        verify(psArray).setCharacterStream(2, text);

        final PreparedStatement psList = mock(PreparedStatement.class);
        listSetter.accept(psList, List.of("hello", text));
        verify(psList).setObject(1, "hello");
        verify(psList).setCharacterStream(2, text);
    }

    @Test
    public void testTriParametersSetterAccept() throws SQLException {
        Jdbc.TriParametersSetter<PreparedStatement, String> setter = (parsedSql, ps, param) -> ps.setString(1, param);
        assertDoesNotThrow(() -> setter.accept(mockParsedSql, mockPreparedStatement, "test"));
        verify(mockPreparedStatement).setString(1, "test");
    }

    @Test
    public void testTriParametersSetterDoNothing() throws SQLException {
        Jdbc.TriParametersSetter<Object, Object> setter = Jdbc.TriParametersSetter.DO_NOTHING;
        assertDoesNotThrow(() -> setter.accept(mockParsedSql, mockPreparedStatement, "param"));
        verifyNoInteractions(mockPreparedStatement);
    }

    // Temporal binding & timestamp overlap

    @Test
    void inSqlDateRangeAndLocalDateTypeRejectOutOfRangeDates() throws Exception {
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(2026, 6, 15)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(1970, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-200_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-289_999_999, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-290_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-292_269_053, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(289_999_999, 12, 31)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(290_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(292_278_994, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(-292_269_054, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(-293_000_001, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(292_278_995, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(293_000_001, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.MAX));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.MIN));

        final PreparedStatement ps = mock(PreparedStatement.class);
        final CallableStatement cs = mock(CallableStatement.class);
        final Type<LocalDate> localDateType = Type.of(LocalDate.class);

        Jdbc.setTypedParameter(ps, 1, localDateType, LocalDate.MAX);
        verify(ps).setObject(1, LocalDate.MAX);

        Jdbc.setTypedParameter(cs, "d", localDateType, LocalDate.MIN);
        verify(cs).setObject("d", LocalDate.MIN);

        Jdbc.setTypedParameter(ps, 3, fieldType("jdkOptionalLocalDate"), Optional.of(LocalDate.MAX));
        verify(ps).setObject(3, LocalDate.MAX);

        final SQLException psDriverFailure = new SQLException("unsupported LocalDate");
        doThrow(psDriverFailure).when(ps).setObject(4, LocalDate.MAX);
        assertSame(psDriverFailure, assertThrows(SQLException.class, () -> Jdbc.setTypedParameter(ps, 4, localDateType, LocalDate.MAX)));

        final SQLException csDriverFailure = new SQLException("unsupported LocalDate by name");
        doThrow(csDriverFailure).when(cs).setObject("dFail", LocalDate.MIN);
        assertSame(csDriverFailure, assertThrows(SQLException.class, () -> Jdbc.setTypedParameter(cs, "dFail", localDateType, LocalDate.MIN)));

        verify(ps, never()).setDate(anyInt(), any(Date.class));
        verify(cs, never()).setDate(anyString(), any(Date.class));

        final LocalDate ordinary = LocalDate.of(2026, 6, 15);
        Jdbc.setTypedParameter(ps, 5, localDateType, ordinary);
        verify(ps).setObject(5, ordinary);

        final LocalDate extremeRepresentableBce = LocalDate.of(-290_000_000, 1, 1);
        Jdbc.setTypedParameter(ps, 2, localDateType, extremeRepresentableBce);
        verify(ps).setObject(2, extremeRepresentableBce);
    }

    @Test
    @SuppressWarnings("unchecked")
    void customTemporalTypesKeepControlOfOutOfRangeValues() throws Exception {
        final Type<Object> custom = mock(Type.class);
        final CallableStatement statement = mock(CallableStatement.class);
        final GregorianCalendar calendar = new GregorianCalendar();
        calendar.setTimeInMillis(Long.MIN_VALUE);
        final XMLGregorianCalendar xml = DatatypeFactory.newInstance().newXMLGregorianCalendar("999999999-01-01T00:00:00Z");

        for (final Object value : List.of(LocalDate.MAX, LocalDateTime.MAX, OffsetDateTime.MAX, LocalDateTime.MAX.atZone(ZoneOffset.UTC), calendar, xml)) {
            Jdbc.setTypedParameter(statement, 1, custom, value);
            Jdbc.setTypedParameter(statement, "value", custom, value);

            verify(custom).set(statement, 1, value);
            verify(custom).set(statement, "value", value);
        }
        verifyNoInteractions(statement);
    }

    @Test
    void wrappedTemporalBindingsRespectTimestampLimits() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final Object nested = Holder.of(u.Nullable.of(u.Optional.of(Instant.MAX)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, 1, fieldType("nestedInstantHolder"), nested));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, "instant", fieldType("nestedInstantHolder"), nested));
        verifyNoInteractions(statement);

        doThrow(new SQLFeatureNotSupportedException()).when(statement).setObject(1, LocalDateTime.MAX);
        assertThrows(SQLFeatureNotSupportedException.class,
                () -> Jdbc.setTypedParameter(statement, 1, fieldType("jdkOptionalLocalDateTime"), Optional.of(LocalDateTime.MAX)));
        Jdbc.setTypedParameter(statement, "local", fieldType("jdkOptionalLocalDateTime"), Optional.of(LocalDateTime.MAX));
        verify(statement).setObject("local", LocalDateTime.MAX);
    }

    @ParameterizedTest
    @ValueSource(strings = { "2024-02-29T12:34:56.789Z", "12:34:56Z", "290000000-01-01T00:00:00Z" })
    void setTypedParameterBindsRepresentableXmlDateOrTime(final String lexicalValue) throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final XMLGregorianCalendar value = DatatypeFactory.newInstance().newXMLGregorianCalendar(lexicalValue);
        final Timestamp expected = new Timestamp(value.toGregorianCalendar().getTimeInMillis());

        Jdbc.setTypedParameter(statement, 1, Type.of(XMLGregorianCalendar.class), value);

        verify(statement).setTimestamp(1, expected);
    }

    @Test
    void xmlYearsCannotWrapBeforeBinding() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        for (final String year : List.of("999999999", "-999999999", "4294967297", "292278995", "-292275056")) {
            final XMLGregorianCalendar value = DatatypeFactory.newInstance().newXMLGregorianCalendar(year + "-01-01T00:00:00Z");
            assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, 1, Type.of(XMLGregorianCalendar.class), value));
        }
        verifyNoInteractions(statement);
    }

    @Test
    void xmlCalendarBelowMinTimestampMillisIsRejectedWithoutYearWrap() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final GregorianCalendar calendar = new GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"));
        calendar.setGregorianChange(new java.util.Date(Long.MIN_VALUE));
        calendar.setTimeInMillis(Jdbc.MIN_TIMESTAMP_MILLIS - 1);
        final XMLGregorianCalendar value = DatatypeFactory.newInstance().newXMLGregorianCalendar(calendar);

        assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, 1, Type.of(XMLGregorianCalendar.class), value));
        verifyNoInteractions(statement);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void iteratorBatchesRejectOverflowAndCloseOnFailure(final boolean typed) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(statement);
        assertThrows(IllegalArgumentException.class, () -> addBatchParameter(query, Instant.MAX, typed));
        verify(statement).close();

        final PreparedStatement nativeStatement = mock(PreparedStatement.class);
        addBatchParameter(new PreparedQuery(nativeStatement), LocalDateTime.MAX, typed);
        verify(nativeStatement).setObject(1, LocalDateTime.MAX);
        verify(nativeStatement).addBatch();

        final PreparedStatement unsupported = mock(PreparedStatement.class);
        doThrow(new SQLFeatureNotSupportedException()).when(unsupported).setObject(1, LocalDateTime.MAX);
        assertThrows(SQLFeatureNotSupportedException.class, () -> addBatchParameter(new PreparedQuery(unsupported), LocalDateTime.MAX, typed));
        verify(unsupported).close();
    }

    private static <T> void addBatchParameter(final PreparedQuery query, final T value, final boolean typed) throws SQLException {
        if (typed) {
            @SuppressWarnings("unchecked")
            final Class<T> type = (Class<T>) value.getClass();
            query.addBatchParameters(List.of(value).iterator(), type);
        } else {
            query.addBatchParameters(List.of(value).iterator());
        }
    }

    @Test
    void timestampHintsPreserveNanosAndAcceptTheFullInstantRange() {
        final List<Instant> limits = List.of(Instant.MIN, Instant.MAX.minusNanos(1), Instant.ofEpochMilli(Long.MIN_VALUE),
                Instant.ofEpochMilli(Long.MAX_VALUE));
        for (final Instant instant : limits) {
            assertNotEquals(DaoUtil.normalizedMatchCandidate(instant), DaoUtil.normalizedMatchCandidate(instant.plusNanos(1)));
        }

        for (final OffsetDateTime time : List.of(OffsetDateTime.MIN, OffsetDateTime.MAX)) {
            assertEquals(DaoUtil.normalizedMatchCandidate(time.toInstant()), DaoUtil.normalizedMatchCandidate(time));
            assertEquals(DaoUtil.normalizedMatchCandidate(time), DaoUtil.normalizedMatchCandidate(time.toZonedDateTime()));
        }

        assertNotEquals(DaoUtil.normalizedMatchCandidate(Timestamp.from(Instant.EPOCH)),
                DaoUtil.normalizedMatchCandidate(Timestamp.from(Instant.EPOCH.plusNanos(1))));
    }

    @Test
    void matchesBothOccurrencesOfTheRepeatedHour(@TempDir final Path directory) throws Exception {
        // H2 uses the JVM default zone for setTimestamp. Keep that zone local to this test process.
        final Path output = directory.resolve("timestamp-overlap.log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xms16m", "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-Duser.timezone=America/Los_Angeles", "-cp", System.getProperty("java.class.path"),
                TimestampOverlapProbe.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Timestamp overlap test timed out");
            if (child.exitValue() != 0) {
                final String log = Files.readString(output);
                fail("Timestamp overlap test failed\n" + log.substring(Math.max(0, log.length() - 4096)));
            }
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    public static final class TimestampOverlapProbe {
        public static void main(final String[] args) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:timestamp_overlap");
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE overlap_entry(stamp TIMESTAMP(9) PRIMARY KEY, sql_stamp TIMESTAMP(9), date_stamp TIMESTAMP(9), "
                        + "offset_stamp TIMESTAMP(9), zoned_stamp TIMESTAMP(9), calendar_stamp TIMESTAMP(9), label VARCHAR(20))");
                final String stamps = String.join(", ", Collections.nCopies(6, "TIMESTAMP '2025-11-02 01:30:00.123'"));
                statement.execute("INSERT INTO overlap_entry VALUES (" + stamps + ", 'stored')");

                final OverlapEntryDao dao = JdbcUtil.createDao(OverlapEntryDao.class, source);
                final Instant earlier = Instant.parse("2025-11-02T08:30:00.123Z");
                final Instant later = earlier.plusSeconds(3600);
                final OverlapEntry stored = dao.getOrNull(earlier);
                assertEquals(earlier, stored.stamp);
                assertEquals(earlier, dao.getOrNull(later).stamp);

                final OverlapEntry alias = new OverlapEntry();
                alias.stamp = later;
                alias.sqlStamp = Timestamp.from(later);
                alias.dateStamp = java.util.Date.from(later);
                alias.zonedStamp = later.atZone(ZoneId.systemDefault());
                alias.offsetStamp = alias.zonedStamp.toOffsetDateTime();
                alias.calendarStamp = Calendar.getInstance();
                alias.calendarStamp.setTimeInMillis(later.toEpochMilli());
                final List<OverlapEntry> entries = List.of(stored, alias);
                assertEquals(2, dao.batchRefresh(entries, List.of("label"), 10));
                assertEquals("stored", alias.label);
                assertSame(later, alias.stamp);

                dao.loadJoinEntities(entries, "matches");
                assertEquals(earlier, stored.matches.getFirst().stamp);
                assertEquals(earlier, alias.matches.getFirst().stamp);

                final List<String> keys = List.of("stamp", "sqlStamp", "dateStamp", "offsetStamp", "zonedStamp", "calendarStamp");
                for (final int batchSize : List.of(1, 10)) {
                    alias.label = "updated" + batchSize;
                    final List<OverlapEntry> saved = dao.batchUpsert(entries, keys, batchSize);
                    assertSame(saved.getFirst(), saved.getLast());
                    assertEquals(alias.label, dao.getOrNull(earlier).label);
                }
            }
        }
    }

    @Data
    @Table("overlap_entry")
    public static class OverlapEntry {
        @Id
        private Instant stamp;
        private Timestamp sqlStamp;
        private java.util.Date dateStamp;
        private OffsetDateTime offsetStamp;
        private ZonedDateTime zonedStamp;
        private Calendar calendarStamp;
        private String label;
        @JoinedBy({ "stamp", "sqlStamp", "dateStamp", "offsetStamp", "zonedStamp", "calendarStamp" })
        private List<OverlapEntry> matches;
    }

    public interface OverlapEntryDao extends CrudDao<OverlapEntry, Instant, OverlapEntryDao>, CrudJoinEntityHelper<OverlapEntry, Instant, OverlapEntryDao> {
    }

    // JDBC value-object binding

    @ParameterizedTest
    @EnumSource(JdbcValue.class)
    void setObjectPreservesJdbcValuesAcrossQueryWrappers(final JdbcValue kind) throws Exception {
        final Object value = mock(kind.type);
        final PreparedStatement prepared = mock(PreparedStatement.class);
        new PreparedQuery(prepared).setObject(1, value);
        kind.verifyIndex(prepared, 1, value);
        verifyNoMoreInteractions(prepared);

        final PreparedStatement named = mock(PreparedStatement.class);
        new NamedQuery(named, ParsedSql.parse("SELECT :value, :value")).setObject("value", value);
        kind.verifyIndex(named, 1, value);
        kind.verifyIndex(named, 2, value);
        verifyNoMoreInteractions(named);

        final CallableStatement callable = mock(CallableStatement.class);
        new CallableQuery(callable).setObject(1, value);
        kind.verifyIndex(callable, 1, value);
        verifyNoMoreInteractions(callable);
    }

    @Test
    void sqlXmlSetObjectStoresItsContent() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:xml_binding_" + System.nanoTime())) {
            final SQLXML xml = conn.createSQLXML();
            try {
                xml.setString("<a>1</a>");
                try (PreparedQuery query = JdbcUtil.prepareQuery(conn, "SELECT CAST(? AS CLOB)")) {
                    assertEquals("<a>1</a>", query.setObject(1, xml).queryForString().get());
                }
            } finally {
                xml.free();
            }
        }
    }
}
