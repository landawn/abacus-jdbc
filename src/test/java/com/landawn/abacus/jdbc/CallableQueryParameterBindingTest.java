package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.JDBCType;
import java.sql.NClob;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.u;

class CallableQueryParameterBindingTest extends CallableQueryTestSupport {

    public record SharedInputs(Object first, InputStream second, Reader third, Object fourth) {
    }

    // A driver may either read during the setter or wait for execute(). Every parameter needs its own cursor in both cases.
    @ParameterizedTest
    @ValueSource(strings = { "map", "bean", "selected" })
    void distinctNamesSharingInputsReceiveIndependentCopies(final String source) throws Exception {
        final InputStream bytes = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final Reader text = new StringReader("a\u03b2");
        final SharedInputs bean = new SharedInputs(bytes, bytes, text, text);
        final Map<String, String> values = new HashMap<>();
        Mockito.doAnswer(call -> {
            final StringWriter content = new StringWriter();
            call.<Reader> getArgument(1).transferTo(content);
            values.put(call.getArgument(0), content.toString());
            return null;
        }).when(callableStatement).setCharacterStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(Reader.class));

        switch (source) {
            case "map" -> callableQuery.setParameters(Map.of("first", bytes, "second", bytes, "third", text, "fourth", text));
            case "bean" -> callableQuery.setParameters(bean);
            default -> callableQuery.setParameters(bean, List.of("third", "first", "fourth", "second", "third"));
        }

        assertEquals(Map.of("third", "a\u03b2", "fourth", "a\u03b2"), values);
        verify(callableStatement, Mockito.times(2)).setCharacterStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(Reader.class));
        final ArgumentCaptor<InputStream> bound = ArgumentCaptor.forClass(InputStream.class);
        verify(callableStatement, Mockito.times(2)).setBinaryStream(ArgumentMatchers.anyString(), bound.capture());
        for (final InputStream copy : bound.getAllValues()) {
            assertArrayEquals(new byte[] { 1, 2, 3 }, copy.readAllBytes());
        }
        assertEquals(-1, text.read(), "the original reader must remain open");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapLookaheadCannotReplaceTheCurrentProcedureInput() throws SQLException {
        final Reader first = new StringReader("first");
        final Reader second = new StringReader("second");
        final Holder<Reader> holder = Holder.of(first);
        final Map<String, Holder<Reader>> parameters = Mockito.mock(Map.class);
        final Set<Map.Entry<String, Holder<Reader>>> entries = Mockito.mock(Set.class);
        final Iterator<Map.Entry<String, Holder<Reader>>> iterator = Mockito.mock(Iterator.class);
        when(parameters.entrySet()).thenReturn(entries);
        when(entries.iterator()).thenReturn(iterator);
        when(iterator.next()).thenReturn(Map.entry("a", holder)).thenReturn(Map.entry("b", holder));
        // A lazy map can prefetch its next value in hasNext() using the same holder.
        when(iterator.hasNext()).thenReturn(true).thenAnswer(invocation -> {
            holder.setValue(second);
            return true;
        }).thenReturn(false);

        callableQuery.setParameters(parameters);

        verify(callableStatement).setCharacterStream("a", first);
        verify(callableStatement).setCharacterStream("b", second);
    }

    @Test
    void aliasesOfOnePropertyBindUnderBothListedNamesInOrder() throws Exception {
        final ObjectPayloadBean bean = new ObjectPayloadBean();
        bean.setPayload(new ByteArrayInputStream(new byte[] { 7 }));
        final Map<String, Integer> values = new LinkedHashMap<>();
        Mockito.doAnswer(call -> {
            values.put(call.getArgument(0), call.<InputStream> getArgument(1).read());
            return null;
        }).when(callableStatement).setBinaryStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(InputStream.class));

        callableQuery.setParameters(bean, List.of("payload", "PAYLOAD", "payload"));

        assertEquals(List.of("payload", "PAYLOAD"), List.copyOf(values.keySet()));
        assertEquals(List.of(7, 7), List.copyOf(values.values()));
    }

    @Test
    void unsharedInputsAndScalarsKeepTheirOrderAndNullBindings() throws Exception {
        final InputStream input = new ByteArrayInputStream(new byte[] { 7 });
        final Reader text = new StringReader("abc");
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("id", 12);
        parameters.put("payload", input);
        parameters.put("other", null);
        parameters.put("text", text);

        callableQuery.setParameters((Object) parameters);

        final var order = Mockito.inOrder(callableStatement);
        order.verify(callableStatement).setInt("id", 12);
        order.verify(callableStatement).setBinaryStream("payload", input);
        order.verify(callableStatement).setObject("other", null);
        order.verify(callableStatement).setCharacterStream("text", text);
        assertEquals(7, input.read());
        assertEquals('a', text.read());
    }

    @Test
    void invalidLaterKeyLeavesSharedInputUntouched() throws Exception {
        final InputStream input = new ByteArrayInputStream(new byte[] { 7 });
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("first", input);
        parameters.put("second", input);
        parameters.put(" ", "invalid");

        assertThrows(IllegalArgumentException.class, () -> callableQuery.setParameters(parameters));
        verify(callableStatement, never()).setBinaryStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(InputStream.class));
        verify(callableStatement).close();
        assertEquals(7, input.read());
    }

    @Test
    void sharedInputReadFailureClosesTheQueryBeforeAnyCopyIsBound() throws SQLException {
        final IOException failure = new IOException("read");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        };
        final SQLException error = assertThrows(SQLException.class, () -> callableQuery.setParameters(Map.of("first", input, "second", input)));
        assertSame(failure, error.getCause());
        verify(callableStatement, never()).setBinaryStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(InputStream.class));
        verify(callableStatement).close();
    }

    @Test
    void closedQueryDoesNotConsumeSharedReader() throws Exception {
        final Reader text = new StringReader("value");
        callableQuery.close();
        assertThrows(IllegalStateException.class, () -> callableQuery.setParameters(Map.of("first", text, "second", text)));
        assertEquals('v', text.read());
    }

    @com.landawn.abacus.annotation.Entity
    private static final class ParameterMap extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
    }

    @Test
    void objectOverloadUsesMapEntriesEvenForAnEntityClass() throws SQLException {
        final Map<String, Object> parameters = new ParameterMap();
        parameters.put("code", "abc");
        callableQuery.setParameters((Object) parameters);
        verify(callableStatement).setString("code", "abc");
    }

    // An EntityId was rejected as neither a bean nor a map, unlike in NamedQuery.
    @Test
    void objectOverloadBindsEntityIdByKey() throws Exception {
        final InputStream input = new ByteArrayInputStream(new byte[] { 7 });

        assertSame(callableQuery, callableQuery.setParameters(Seid.of("Order.id", 12L, "Order.code", null)));
        verify(callableStatement).setLong("id", 12L);
        verify(callableStatement).setObject("code", null);

        callableQuery.setParameters(Seid.of("first", input, "second", input));
        final ArgumentCaptor<InputStream> bound = ArgumentCaptor.forClass(InputStream.class);
        verify(callableStatement).setBinaryStream(eq("first"), bound.capture());
        verify(callableStatement).setBinaryStream(eq("second"), bound.capture());
        for (final InputStream copy : bound.getAllValues()) {
            assertArrayEquals(new byte[] { 7 }, copy.readAllBytes());
        }
        verify(callableStatement, never()).close();
    }

    // The properties of such a class, not its keys, were sent to the driver as procedure parameter names.
    @Test
    void objectOverloadUsesEntityIdEntriesEvenForABeanClass() throws SQLException {
        final EntityId id = mock(BeanLikeEntityId.class);
        final Set<Map.Entry<String, Object>> entries = Set.of(Map.entry("code", "abc"));
        when(id.entrySet()).thenReturn(entries);

        callableQuery.setParameters(id);

        verify(callableStatement).setString("code", "abc");
        verify(callableStatement, never()).setString(eq("label"), any());
    }

    @Test
    void failedEntityIdBindingClosesTheQuery() throws SQLException {
        final SQLException failure = new SQLException("unknown parameter");
        doThrow(failure).when(callableStatement).setString("code", "abc");

        assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.setParameters(Seid.of("code", "abc"))));
        verify(callableStatement).close();
    }

    public abstract static class BeanLikeEntityId implements EntityId {
        private String label;

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "unicode \u03bb" })
    void setNString_charSequence_bindsTextOrSqlNull(final String value) throws SQLException {
        final CharSequence characters = value == null ? null : new StringBuilder(value);

        assertSame(callableQuery, callableQuery.setNString("text", characters));
        verify(callableStatement).setNString("text", value);
    }

    // Tests for setNull by name overloads
    @Test
    public void testSetNull_ByName_SqlType() throws SQLException {
        CallableQuery result = callableQuery.setNull("param", Types.INTEGER);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("param", Types.INTEGER);
    }

    @Test
    public void testSetNull_ByName_SqlTypeAndTypeName() throws SQLException {
        CallableQuery result = callableQuery.setNull("param", Types.STRUCT, "MY_TYPE");
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("param", Types.STRUCT, "MY_TYPE");
    }

    // Tests for setBoolean by name (primitive)
    @Test
    public void testSetBoolean_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setBoolean("active", true);
        assertSame(callableQuery, result);
        verify(callableStatement).setBoolean("active", true);
    }

    @Test
    public void testSetBoolean_NullValue() throws SQLException {
        CallableQuery result = callableQuery.setBoolean("active", (Boolean) null);

        assertSame(callableQuery, result);
        verify(callableStatement).setNull("active", Types.BOOLEAN);
    }

    // Tests for setBoolean non-null Boolean wrapper
    @Test
    public void testSetBoolean_ByName_BooleanNonNull() throws SQLException {
        CallableQuery result = callableQuery.setBoolean("active", Boolean.TRUE);
        assertSame(callableQuery, result);
        verify(callableStatement).setBoolean("active", true);
    }

    // Tests for setByte by name
    @Test
    public void testSetByte_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setByte("code", (byte) 5);
        assertSame(callableQuery, result);
        verify(callableStatement).setByte("code", (byte) 5);
    }

    @Test
    public void testSetByte_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setByte("code", (Byte) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("code", Types.TINYINT);
    }

    @Test
    public void testSetByte_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setByte("code", Byte.valueOf((byte) 3));
        assertSame(callableQuery, result);
        verify(callableStatement).setByte("code", (byte) 3);
    }

    // Tests for setShort by name
    @Test
    public void testSetShort_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setShort("s", (short) 100);
        assertSame(callableQuery, result);
        verify(callableStatement).setShort("s", (short) 100);
    }

    @Test
    public void testSetShort_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setShort("s", (Short) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("s", Types.SMALLINT);
    }

    @Test
    public void testSetShort_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setShort("s", (Short) (short) 7);
        assertSame(callableQuery, result);
        verify(callableStatement).setShort("s", (short) 7);
    }

    // Tests for setInt by name
    @Test
    public void testSetInt_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setInt("count", 42);
        assertSame(callableQuery, result);
        verify(callableStatement).setInt("count", 42);
    }

    @Test
    public void testSetInt_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setInt("count", (Integer) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("count", Types.INTEGER);
    }

    @Test
    public void testSetInt_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setInt("count", Integer.valueOf(42));
        assertSame(callableQuery, result);
        verify(callableStatement).setInt("count", 42);
    }

    // Tests for setLong by name
    @Test
    public void testSetLong_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setLong("id", 1000L);
        assertSame(callableQuery, result);
        verify(callableStatement).setLong("id", 1000L);
    }

    @Test
    public void testSetLong_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setLong("id", (Long) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("id", Types.BIGINT);
    }

    // setLong(String, BigInteger) - non-null path
    @Test
    public void testSetLong_ByName_BigIntegerNonNull() throws SQLException {
        CallableQuery result = callableQuery.setLong("param", new BigInteger("12345"));
        assertSame(callableQuery, result);
        verify(callableStatement).setLong("param", 12345L);
    }

    // setLong(String, BigInteger) - null path
    @Test
    public void testSetLong_ByName_BigIntegerNull() throws SQLException {
        CallableQuery result = callableQuery.setLong("param", (BigInteger) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("param", Types.BIGINT);
    }

    @Test
    public void testSetLong_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setLong("id", Long.valueOf(1000L));
        assertSame(callableQuery, result);
        verify(callableStatement).setLong("id", 1000L);
    }

    @Test
    public void testSetLong_ByName_BigIntegerNonNull_Exact() throws SQLException {
        final java.math.BigInteger val = java.math.BigInteger.valueOf(9999L);
        CallableQuery result = callableQuery.setLong("bi", val);
        assertSame(callableQuery, result);
        verify(callableStatement).setLong("bi", 9999L);
    }

    @Test
    public void testSetLongBigIntegerPreservesOverflowWhenCloseHandlerThrows() {
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        callableQuery.onClose(() -> {
            throw closeFailure;
        });

        final ArithmeticException thrown = assertThrows(ArithmeticException.class,
                () -> callableQuery.setLong("bi", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));

        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    // setLong(String, BigInteger) - ArithmeticException closes statement (L436 pc, L437 nc)
    @Test
    public void testSetLong_ByName_BigIntegerTooLarge_ClosesStatement() throws SQLException {
        final java.math.BigInteger huge = new java.math.BigInteger("99999999999999999999");
        assertThrows(ArithmeticException.class, () -> callableQuery.setLong("bi", huge));
        verify(callableStatement).close();
    }

    // Tests for setFloat by name
    @Test
    public void testSetFloat_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setFloat("f", 1.5f);
        assertSame(callableQuery, result);
        verify(callableStatement).setFloat("f", 1.5f);
    }

    @Test
    public void testSetFloat_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setFloat("f", (Float) null);
        assertSame(callableQuery, result);
        // Per JDBC spec, Java float maps to SQL REAL (Types.FLOAT is the alias for Types.DOUBLE).
        verify(callableStatement).setNull("f", Types.REAL);
    }

    @Test
    public void testSetFloat_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setFloat("f", Float.valueOf(2.5f));
        assertSame(callableQuery, result);
        verify(callableStatement).setFloat("f", 2.5f);
    }

    // Tests for setDouble by name
    @Test
    public void testSetDouble_ByName_Primitive() throws SQLException {
        CallableQuery result = callableQuery.setDouble("d", 3.14);
        assertSame(callableQuery, result);
        verify(callableStatement).setDouble("d", 3.14);
    }

    @Test
    public void testSetDouble_ByName_WrapperNull() throws SQLException {
        CallableQuery result = callableQuery.setDouble("d", (Double) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("d", Types.DOUBLE);
    }

    @Test
    public void testSetDouble_ByName_WrapperNonNull() throws SQLException {
        CallableQuery result = callableQuery.setDouble("d", Double.valueOf(3.14));
        assertSame(callableQuery, result);
        verify(callableStatement).setDouble("d", 3.14);
    }

    // Tests for setBigDecimal by name
    @Test
    public void testSetBigDecimal_ByName_NonNull() throws SQLException {
        BigDecimal bd = new BigDecimal("123.45");
        CallableQuery result = callableQuery.setBigDecimal("amount", bd);
        assertSame(callableQuery, result);
        verify(callableStatement).setBigDecimal("amount", bd);
    }

    @Test
    public void testSetBigDecimal_ByName_Null() throws SQLException {
        // setBigDecimal(String, BigDecimal) calls cstmt.setBigDecimal with null directly (no setNull)
        CallableQuery result = callableQuery.setBigDecimal("amount", (BigDecimal) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setBigDecimal("amount", null);
    }

    // setBigDecimal(String, BigInteger) - non-null path
    @Test
    public void testSetBigDecimal_ByName_BigIntegerNonNull() throws SQLException {
        BigInteger val = new BigInteger("9999");
        CallableQuery result = callableQuery.setBigDecimal("param", val);
        assertSame(callableQuery, result);
        verify(callableStatement).setBigDecimal("param", new BigDecimal(val));
    }

    // setBigDecimal(String, BigInteger) - null path
    @Test
    public void testSetBigDecimal_ByName_BigIntegerNull() throws SQLException {
        CallableQuery result = callableQuery.setBigDecimal("param", (BigInteger) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("param", Types.DECIMAL);
    }

    @Test
    public void testSetBigDecimal_ByName_BigIntegerNull2() throws SQLException {
        CallableQuery result = callableQuery.setBigDecimal("x", (java.math.BigInteger) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("x", Types.DECIMAL);
    }

    @Test
    public void testSetBigDecimal_ByName_BigIntegerNonNull2() throws SQLException {
        final java.math.BigInteger val = new java.math.BigInteger("12345");
        CallableQuery result = callableQuery.setBigDecimal("x", val);
        assertSame(callableQuery, result);
        verify(callableStatement).setBigDecimal("x", new java.math.BigDecimal(val));
    }

    // setBigIntegerAsString(String, BigInteger) - delegates to setString
    @Test
    public void testSetBigIntegerAsString_NonNull() throws SQLException {
        BigInteger val = new BigInteger("42");
        CallableQuery result = callableQuery.setBigIntegerAsString("param", val);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("param", "42");
    }

    // setBigIntegerAsString(String, BigInteger) — delegates to setString(String, BigInteger)
    @Test
    public void testSetBigIntegerAsString_ByName_NonNull() throws SQLException {
        BigInteger val = new BigInteger("12345678901234567890");
        CallableQuery result = callableQuery.setBigIntegerAsString("bigStr", val);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("bigStr", val.toString(10));
    }

    @Test
    public void testSetBigIntegerAsString_ByName_Null() throws SQLException {
        CallableQuery result = callableQuery.setBigIntegerAsString("bigStr", null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("bigStr", Types.VARCHAR);
    }

    @Test
    public void testSetString_ByName_Char() throws SQLException {
        CallableQuery result = callableQuery.setString("grade", 'A');
        assertSame(callableQuery, result);
        verify(callableStatement).setString("grade", "A");
    }

    // Tests for setString by name
    @Test
    public void testSetString_ByName_NonNull() throws SQLException {
        CallableQuery result = callableQuery.setString("name", "Alice");
        assertSame(callableQuery, result);
        verify(callableStatement).setString("name", "Alice");
    }

    @Test
    public void testSetString_ByName_Null() throws SQLException {
        // setString(String, String) calls cstmt.setString with null directly
        CallableQuery result = callableQuery.setString("name", (String) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("name", null);
    }

    @Test
    public void testSetString_ByName_CharSequenceNonNull() throws SQLException {
        CallableQuery result = callableQuery.setString("msg", new StringBuilder("hello"));
        assertSame(callableQuery, result);
        verify(callableStatement).setString("msg", "hello");
    }

    @Test
    public void testSetString_ByName_CharacterNonNull() throws SQLException {
        CallableQuery result = callableQuery.setString("init", Character.valueOf('Z'));
        assertSame(callableQuery, result);
        verify(callableStatement).setString("init", "Z");
    }

    @Test
    public void testSetString_ByName_CharacterNull() throws SQLException {
        CallableQuery result = callableQuery.setString("init", (Character) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("init", (String) null);
    }

    @Test
    public void testSetString_ByName_BigIntegerNonNull() throws SQLException {
        final java.math.BigInteger bi = new java.math.BigInteger("999");
        CallableQuery result = callableQuery.setString("val", bi);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("val", "999");
    }

    @Test
    public void testSetString_ByName_BigIntegerNull() throws SQLException {
        CallableQuery result = callableQuery.setString("val", (java.math.BigInteger) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setNull("val", Types.VARCHAR);
    }

    // setString(String, CharSequence) - null branch (L645 pc)
    @Test
    public void testSetString_ByName_CharSequenceNull() throws SQLException {
        CallableQuery result = callableQuery.setString("msg", (CharSequence) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("msg", (String) null);
    }

    // setNString(String, String) — not previously tested
    @Test
    public void testSetNString_ByName() throws SQLException {
        CallableQuery result = callableQuery.setNString("nname", "unicode");
        assertSame(callableQuery, result);
        verify(callableStatement).setNString("nname", "unicode");
    }

    // setDate(String, java.util.Date) - non-null util.Date path
    @Test
    public void testSetDate_ByName_UtilDate() throws SQLException {
        java.util.Date date = new java.util.Date(1000L);
        CallableQuery result = callableQuery.setDate("param", date);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("param", new java.sql.Date(1000L));
    }

    // setDate(String, LocalDate) - non-null path
    @Test
    public void testSetDate_ByName_LocalDate() throws SQLException {
        LocalDate ld = LocalDate.of(2024, 1, 15);
        CallableQuery result = callableQuery.setDate("param", ld);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("param", java.sql.Date.valueOf(ld));
    }

    // setDate(String, java.util.Date) - java.sql.Date instance branch (L768 pc)
    @Test
    public void testSetDate_ByName_UtilDateAsSqlDate() throws SQLException {
        java.sql.Date sqlDate = new java.sql.Date(System.currentTimeMillis());
        CallableQuery result = callableQuery.setDate("dt", (java.util.Date) sqlDate);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("dt", sqlDate);
    }

    // Tests for setDate by name
    @Test
    public void testSetDate_ByName_NonNull() throws SQLException {
        Date date = new Date(System.currentTimeMillis());
        CallableQuery result = callableQuery.setDate("dt", date);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("dt", date);
    }

    @Test
    public void testSetDate_ByName_Null() throws SQLException {
        // setDate(String, Date) calls cstmt.setDate with null directly
        CallableQuery result = callableQuery.setDate("dt", (Date) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("dt", (Date) null);
    }

    // setDate(String, java.util.Date) - null branch (L768 pc)
    @Test
    public void testSetDate_ByName_UtilDateNull() throws SQLException {
        CallableQuery result = callableQuery.setDate("dt", (java.util.Date) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("dt", (java.sql.Date) null);
    }

    // setDate(String, LocalDate) - null branch (L788 pc)
    @Test
    public void testSetDate_ByName_LocalDateNull() throws SQLException {
        CallableQuery result = callableQuery.setDate("dt", (LocalDate) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setDate("dt", (java.sql.Date) null);
    }

    @Test
    void setDate_localDateOverflow_closesQuery() throws SQLException {
        for (final LocalDate outOfRange : List.of(LocalDate.MAX, LocalDate.MIN)) {
            final CallableStatement cs = mock(CallableStatement.class);
            final CallableQuery cq = new CallableQuery(cs);
            final IllegalArgumentException cqEx = assertThrows(IllegalArgumentException.class, () -> cq.setDate("d1", outOfRange));
            assertTrue(cqEx.getMessage().contains("java.sql.Date"));
            assertTrue(cq.isClosed);
            verify(cs).close();
            verify(cs, never()).setDate(anyString(), any());
        }
    }

    // setTime(String, java.util.Date) - non-null util.Date path
    @Test
    public void testSetTime_ByName_UtilDate() throws SQLException {
        java.util.Date date = new java.util.Date(5000L);
        CallableQuery result = callableQuery.setTime("param", date);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("param", new java.sql.Time(5000L));
    }

    // setTime(String, LocalTime) - non-null path
    @Test
    public void testSetTime_ByName_LocalTime() throws SQLException {
        LocalTime lt = LocalTime.of(14, 30, 0);
        CallableQuery result = callableQuery.setTime("param", lt);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("param", java.sql.Time.valueOf(lt));
    }

    // setTime(String, java.util.Date) - java.sql.Time instance branch (L830 pc)
    @Test
    public void testSetTime_ByName_UtilDateAsSqlTime() throws SQLException {
        java.sql.Time sqlTime = new java.sql.Time(System.currentTimeMillis());
        CallableQuery result = callableQuery.setTime("t", (java.util.Date) sqlTime);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("t", sqlTime);
    }

    // Tests for setTime by name
    @Test
    public void testSetTime_ByName_NonNull() throws SQLException {
        Time time = new Time(System.currentTimeMillis());
        CallableQuery result = callableQuery.setTime("t", time);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("t", time);
    }

    @Test
    public void testSetTime_ByName_Null() throws SQLException {
        // setTime(String, Time) calls cstmt.setTime with null directly
        CallableQuery result = callableQuery.setTime("t", (Time) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("t", (Time) null);
    }

    // setTime(String, java.util.Date) - null branch (L830 pc)
    @Test
    public void testSetTime_ByName_UtilDateNull() throws SQLException {
        CallableQuery result = callableQuery.setTime("t", (java.util.Date) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("t", (java.sql.Time) null);
    }

    // setTime(String, LocalTime) - null branch (L850 pc)
    @Test
    public void testSetTime_ByName_LocalTimeNull() throws SQLException {
        CallableQuery result = callableQuery.setTime("t", (LocalTime) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTime("t", (java.sql.Time) null);
    }

    // setTimestamp(String, java.util.Date) - non-null util.Date path
    @Test
    public void testSetTimestamp_ByName_UtilDate() throws SQLException {
        java.util.Date date = new java.util.Date(9000L);
        CallableQuery result = callableQuery.setTimestamp("param", date);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("param", new java.sql.Timestamp(9000L));
    }

    // setTimestamp(String, LocalDateTime) - non-null path
    @Test
    public void testSetTimestamp_ByName_LocalDateTime() throws SQLException {
        LocalDateTime ldt = LocalDateTime.of(2024, 3, 15, 10, 0, 0);
        CallableQuery result = callableQuery.setTimestamp("param", ldt);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("param", Timestamp.valueOf(ldt));
    }

    // setTimestamp(String, ZonedDateTime) - non-null path
    @Test
    public void testSetTimestamp_ByName_ZonedDateTime() throws SQLException {
        ZonedDateTime zdt = ZonedDateTime.of(2024, 3, 15, 10, 0, 0, 0, ZoneOffset.UTC);
        CallableQuery result = callableQuery.setTimestamp("param", zdt);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("param", Timestamp.from(zdt.toInstant()));
    }

    // setTimestamp(String, OffsetDateTime) - non-null path
    @Test
    public void testSetTimestamp_ByName_OffsetDateTime() throws SQLException {
        OffsetDateTime odt = OffsetDateTime.of(2024, 3, 15, 10, 0, 0, 0, ZoneOffset.UTC);
        CallableQuery result = callableQuery.setTimestamp("param", odt);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("param", Timestamp.from(odt.toInstant()));
    }

    // setTimestamp(String, Instant) - non-null path
    @Test
    public void testSetTimestamp_ByName_Instant() throws SQLException {
        Instant instant = Instant.ofEpochMilli(1000L);
        CallableQuery result = callableQuery.setTimestamp("param", instant);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("param", Timestamp.from(instant));
    }

    // setTimestamp(String, java.util.Date) - java.sql.Timestamp instance branch (L890 pc)
    @Test
    public void testSetTimestamp_ByName_UtilDateAsSqlTimestamp() throws SQLException {
        java.sql.Timestamp ts = new java.sql.Timestamp(System.currentTimeMillis());
        CallableQuery result = callableQuery.setTimestamp("ts", (java.util.Date) ts);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", ts);
    }

    // Tests for setTimestamp by name
    @Test
    public void testSetTimestamp_ByName_NonNull() throws SQLException {
        Timestamp ts = new Timestamp(System.currentTimeMillis());
        CallableQuery result = callableQuery.setTimestamp("ts", ts);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", ts);
    }

    @Test
    public void testSetTimestamp_ByName_Null() throws SQLException {
        // setTimestamp(String, Timestamp) calls cstmt.setTimestamp with null directly
        CallableQuery result = callableQuery.setTimestamp("ts", (Timestamp) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (Timestamp) null);
    }

    // setTimestamp(String, java.util.Date) - null branch (L890 pc)
    @Test
    public void testSetTimestamp_ByName_UtilDateNull() throws SQLException {
        CallableQuery result = callableQuery.setTimestamp("ts", (java.util.Date) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (java.sql.Timestamp) null);
    }

    // setTimestamp(String, LocalDateTime) - null branch (L910 pc)
    @Test
    public void testSetTimestamp_ByName_LocalDateTimeNull() throws SQLException {
        CallableQuery result = callableQuery.setTimestamp("ts", (LocalDateTime) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (java.sql.Timestamp) null);
    }

    // setTimestamp(String, ZonedDateTime) - null branch (L931 pc)
    @Test
    public void testSetTimestamp_ByName_ZonedDateTimeNull() throws SQLException {
        CallableQuery result = callableQuery.setTimestamp("ts", (ZonedDateTime) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (java.sql.Timestamp) null);
    }

    // setTimestamp(String, OffsetDateTime) - null branch (L952 pc)
    @Test
    public void testSetTimestamp_ByName_OffsetDateTimeNull() throws SQLException {
        CallableQuery result = callableQuery.setTimestamp("ts", (OffsetDateTime) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (java.sql.Timestamp) null);
    }

    // setTimestamp(String, Instant) - null branch (L973 pc)
    @Test
    public void testSetTimestamp_ByName_InstantNull() throws SQLException {
        CallableQuery result = callableQuery.setTimestamp("ts", (Instant) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setTimestamp("ts", (java.sql.Timestamp) null);
    }

    @Test
    void setDateTimeTimestamp_byName_withCalendar() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        final Date sqlDate = Date.valueOf(LocalDate.of(2026, 5, 1));
        final Time sqlTime = Time.valueOf("12:34:56");
        final Timestamp sqlTs = Timestamp.valueOf("2026-05-01 12:34:56.123");

        try (CallableQuery cq = new CallableQuery(cs)) {
            cq.setDate("d", sqlDate, utc)
                    .setTime("t", sqlTime, utc)
                    .setTimestamp("ts", sqlTs, utc)
                    .setDate("nd", (Date) null, utc)
                    .setTime("nt", (Time) null, utc)
                    .setTimestamp("nts", (Timestamp) null, utc);
        }

        verify(cs).setDate("d", sqlDate, utc);
        verify(cs).setTime("t", sqlTime, utc);
        verify(cs).setTimestamp("ts", sqlTs, utc);
        verify(cs).setDate("nd", null, utc);
        verify(cs).setTime("nt", null, utc);
        verify(cs).setTimestamp("nts", null, utc);
    }

    // Tests for setBytes by name
    @Test
    public void testSetBytes_ByName_NonNull() throws SQLException {
        byte[] data = { 1, 2, 3 };
        CallableQuery result = callableQuery.setBytes("data", data);
        assertSame(callableQuery, result);
        verify(callableStatement).setBytes("data", data);
    }

    @Test
    public void testSetBytes_ByName_Null() throws SQLException {
        // setBytes(String, byte[]) calls cstmt.setBytes with null directly
        CallableQuery result = callableQuery.setBytes("data", (byte[]) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setBytes("data", null);
    }

    // setAsciiStream(String, InputStream, long) - line 1025
    @Test
    public void testSetAsciiStream_ByName_WithLongLength() throws SQLException {
        InputStream is = new ByteArrayInputStream("data".getBytes());
        callableQuery.setAsciiStream("param", is, 4L);
        verify(callableStatement).setAsciiStream("param", is, 4L);
    }

    // Tests for setAsciiStream by name
    @Test
    public void testSetAsciiStream_ByName_NonNull() throws SQLException {
        InputStream is = new ByteArrayInputStream("hello".getBytes());
        CallableQuery result = callableQuery.setAsciiStream("stream", is);
        assertSame(callableQuery, result);
        verify(callableStatement).setAsciiStream("stream", is);
    }

    // setBinaryStream(String, InputStream, long) - line 1068
    @Test
    public void testSetBinaryStream_ByName_WithLongLength() throws SQLException {
        InputStream is = new ByteArrayInputStream(new byte[] { 1, 2 });
        callableQuery.setBinaryStream("param", is, 2L);
        verify(callableStatement).setBinaryStream("param", is, 2L);
    }

    // Tests for setBinaryStream by name
    @Test
    public void testSetBinaryStream_ByName_NonNull() throws SQLException {
        InputStream is = new ByteArrayInputStream(new byte[] { 1, 2 });
        CallableQuery result = callableQuery.setBinaryStream("stream", is);
        assertSame(callableQuery, result);
        verify(callableStatement).setBinaryStream("stream", is);
    }

    // setCharacterStream(String, Reader, long) - line 1110
    @Test
    public void testSetCharacterStream_ByName_WithLongLength() throws SQLException {
        Reader reader = new StringReader("data");
        callableQuery.setCharacterStream("param", reader, 4L);
        verify(callableStatement).setCharacterStream("param", reader, 4L);
    }

    // Tests for setCharacterStream by name
    @Test
    public void testSetCharacterStream_ByName_NonNull() throws SQLException {
        Reader reader = new StringReader("hello");
        CallableQuery result = callableQuery.setCharacterStream("stream", reader);
        assertSame(callableQuery, result);
        verify(callableStatement).setCharacterStream("stream", reader);
    }

    // setNCharacterStream(String, Reader)
    @Test
    public void testSetNCharacterStream_ByName() throws SQLException {
        Reader reader = new StringReader("nchar");
        callableQuery.setNCharacterStream("param", reader);
        verify(callableStatement).setNCharacterStream("param", reader);
    }

    // setNCharacterStream(String, Reader, long)
    @Test
    public void testSetNCharacterStream_ByName_WithLength() throws SQLException {
        Reader reader = new StringReader("nchar");
        callableQuery.setNCharacterStream("param", reader, 5L);
        verify(callableStatement).setNCharacterStream("param", reader, 5L);
    }

    // setBlob(String, Blob)
    @Test
    public void testSetBlob_ByName_Blob() throws SQLException {
        Blob blob = Mockito.mock(Blob.class);
        callableQuery.setBlob("param", blob);
        verify(callableStatement).setBlob("param", blob);
    }

    // setBlob(String, InputStream)
    @Test
    public void testSetBlob_ByName_InputStream() throws SQLException {
        InputStream is = new ByteArrayInputStream(new byte[] { 1 });
        callableQuery.setBlob("param", is);
        verify(callableStatement).setBlob("param", is);
    }

    // setBlob(String, InputStream, long)
    @Test
    public void testSetBlob_ByName_InputStreamWithLength() throws SQLException {
        InputStream is = new ByteArrayInputStream(new byte[] { 1 });
        callableQuery.setBlob("param", is, 1L);
        verify(callableStatement).setBlob("param", is, 1L);
    }

    // setClob(String, Clob)
    @Test
    public void testSetClob_ByName_Clob() throws SQLException {
        Clob clob = Mockito.mock(Clob.class);
        callableQuery.setClob("param", clob);
        verify(callableStatement).setClob("param", clob);
    }

    // setClob(String, Reader)
    @Test
    public void testSetClob_ByName_Reader() throws SQLException {
        Reader reader = new StringReader("clob");
        callableQuery.setClob("param", reader);
        verify(callableStatement).setClob("param", reader);
    }

    // setClob(String, Reader, long)
    @Test
    public void testSetClob_ByName_ReaderWithLength() throws SQLException {
        Reader reader = new StringReader("clob");
        callableQuery.setClob("param", reader, 4L);
        verify(callableStatement).setClob("param", reader, 4L);
    }

    // setNClob(String, NClob)
    @Test
    public void testSetNClob_ByName_NClob() throws SQLException {
        NClob nclob = Mockito.mock(NClob.class);
        callableQuery.setNClob("param", nclob);
        verify(callableStatement).setNClob("param", nclob);
    }

    // setNClob(String, Reader)
    @Test
    public void testSetNClob_ByName_Reader() throws SQLException {
        Reader reader = new StringReader("nclob");
        callableQuery.setNClob("param", reader);
        verify(callableStatement).setNClob("param", reader);
    }

    // setNClob(String, Reader, long)
    @Test
    public void testSetNClob_ByName_ReaderWithLength() throws SQLException {
        Reader reader = new StringReader("nclob");
        callableQuery.setNClob("param", reader, 5L);
        verify(callableStatement).setNClob("param", reader, 5L);
    }

    // setURL(String, URL)
    @Test
    public void testSetURL_ByName() throws Exception {
        URL url = new URL("https://example.com");
        callableQuery.setURL("param", url);
        verify(callableStatement).setURL("param", url);
    }

    // setSQLXML(String, SQLXML)
    @Test
    public void testSetSQLXML_ByName() throws SQLException {
        SQLXML sqlxml = Mockito.mock(SQLXML.class);
        callableQuery.setSQLXML("param", sqlxml);
        verify(callableStatement).setSQLXML("param", sqlxml);
    }

    // setRowId(String, RowId)
    @Test
    public void testSetRowId_ByName() throws SQLException {
        RowId rowId = Mockito.mock(RowId.class);
        callableQuery.setRowId("param", rowId);
        verify(callableStatement).setRowId("param", rowId);
    }

    @Test
    public void testSetObject_ByName_WithSqlType() throws SQLException {
        CallableQuery result = callableQuery.setObject("obj", "value", Types.VARCHAR);
        assertSame(callableQuery, result);
        verify(callableStatement).setObject("obj", "value", Types.VARCHAR);
    }

    // setObject(String, Object, int, int) - with scale
    @Test
    public void testSetObject_ByName_WithSqlTypeAndScale() throws SQLException {
        CallableQuery result = callableQuery.setObject("param", 123.456, Types.DECIMAL, 2);
        assertSame(callableQuery, result);
        verify(callableStatement).setObject("param", 123.456, Types.DECIMAL, 2);
    }

    // ============================================================================
    // setObject(String, Object, SQLType) — L1552, L1554
    // ============================================================================

    @Test
    public void testSetObject_ByName_SQLType() throws SQLException {
        CallableQuery result = callableQuery.setObject("amount", 123.45, JDBCType.DECIMAL);
        assertSame(callableQuery, result);
        verify(callableStatement).setObject("amount", 123.45, JDBCType.DECIMAL);
    }

    // setObject(String, Object, SQLType, int) — L1576, L1578
    @Test
    public void testSetObject_ByName_SQLTypeAndScale() throws SQLException {
        BigDecimal val = new BigDecimal("99.999");
        CallableQuery result = callableQuery.setObject("price", val, JDBCType.DECIMAL, 2);
        assertSame(callableQuery, result);
        verify(callableStatement).setObject("price", val, JDBCType.DECIMAL, 2);
    }

    // setObject(String, T, Type<T>) happy path — delegates to type.set(cstmt, name, value) — L1601, L1603, L1605
    @SuppressWarnings("unchecked")
    @Test
    public void testSetObject_ByName_WithType() throws SQLException {
        com.landawn.abacus.type.Type<String> type = Mockito.mock(com.landawn.abacus.type.Type.class);
        CallableQuery result = callableQuery.setObject("preferences", "json-value", type);
        assertSame(callableQuery, result);
        verify(type).set(callableStatement, "preferences", "json-value");
    }

    // Tests for setObject by name (null: goes through cstmt.setObject)
    @Test
    public void testSetObject_ByName_Null() throws SQLException {
        CallableQuery result = callableQuery.setObject("obj", (Object) null);
        assertSame(callableQuery, result);
        verify(callableStatement).setObject("obj", null);
    }

    @Test
    void setObject_byName_nullWithSqlTypeRoutesToSetNull() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        try (CallableQuery cq = new CallableQuery(cs)) {
            cq.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, 2);
        }

        verify(cs).setNull("a", Types.VARCHAR);
        verify(cs).setNull("b", Types.DECIMAL);
        verify(cs, never()).setObject(anyString(), any(), anyInt());
        verify(cs, never()).setObject(anyString(), any(), anyInt(), anyInt());
    }

    @Test
    public void testSetObjectByNameNullSQLTypeRejectedBeforeDriverCall() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> callableQuery.setObject("amount", 123.45, (SQLType) null));

        verify(callableStatement, never()).setObject("amount", 123.45, (SQLType) null);
        verify(callableStatement).close();
    }

    @Test
    public void testSetObjectByNameNullSQLTypeAndScaleRejectedBeforeDriverCall() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> callableQuery.setObject("amount", BigDecimal.ONE, (SQLType) null, 2));

        verify(callableStatement, never()).setObject("amount", BigDecimal.ONE, (SQLType) null, 2);
        verify(callableStatement).close();
    }

    // setObject(String, T, Type<T>) null-type validation — checkArgNotNull(type, cs.type) — L1601
    @Test
    public void testSetObject_ByName_WithType_NullType() throws SQLException {
        // checkArgNotNull may close the query before throwing IAE, so use a fresh instance.
        CallableStatement cs = Mockito.mock(CallableStatement.class);
        Connection conn = Mockito.mock(Connection.class);
        when(cs.getConnection()).thenReturn(conn);
        CallableQuery cq = new CallableQuery(cs);
        assertThrows(IllegalArgumentException.class, () -> cq.setObject("p", "v", (com.landawn.abacus.type.Type<String>) null));
    }

    // setParameters(Map) - sets multiple params from a map
    @Test
    public void testSetParameters_WithMap() throws SQLException {
        Map<String, Object> params = new HashMap<>();
        params.put("name", "Alice");
        CallableQuery result = callableQuery.setParameters(params);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("name", "Alice");
    }

    // setParameters(Object entity, List<String> parameterNames) — not previously tested
    @Test
    public void testSetParameters_EntityValid() throws SQLException {
        SimpleTestBean bean = new SimpleTestBean();
        bean.setName("Alice");
        callableQuery.setParameters(bean, java.util.List.of("name"));
        verify(callableStatement).setString("name", "Alice");
    }

    // ============================================================================
    // setParameters(Object) name-based binding dispatch — L1736-1747
    // ============================================================================

    // bean → every property of Beans.getPropNameList(cls) is bound by its property name, in its own loop over the bean's
    // properties (the result equals setParameters(parameters, Beans.getPropNameList(cls)))
    @Test
    public void testSetParameters_ByObject_Bean() throws SQLException {
        SimpleTestBean bean = new SimpleTestBean();
        bean.setName("Alice");
        CallableQuery result = callableQuery.setParameters(bean);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("name", "Alice");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", " " })
    void invalidProcedureParameterNamesCloseTheQuery(final String key) throws SQLException {
        final Map<String, Object> parameters = new HashMap<>();
        parameters.put(key, "value");
        assertThrows(IllegalArgumentException.class, () -> callableQuery.setParameters(parameters));
        verify(callableStatement).close();
    }

    @Test
    void nonStringMapKeyReportsInvalidInputAndClosesAPartiallyBoundQuery() throws SQLException {
        final Map<Object, Object> parameters = new java.util.LinkedHashMap<>();
        parameters.put("name", "Alice");
        parameters.put(42, "invalid");
        assertThrows(IllegalArgumentException.class, () -> callableQuery.setParameters(parameters));
        verify(callableStatement).setString("name", "Alice");
        verify(callableStatement).close();
    }

    @Test
    public void testSetParameters_ByObject_Map() throws SQLException {
        Map<String, Object> params = new HashMap<>();
        params.put("dept", "Sales");
        CallableQuery result = callableQuery.setParameters((Object) params);
        assertSame(callableQuery, result);
        verify(callableStatement).setString("dept", "Sales");
    }

    // neither bean nor Map → close() + IllegalArgumentException with message substring — L1744-1747
    @Test
    public void testSetParameters_ByObject_UnsupportedType() throws SQLException {
        CallableStatement cs = Mockito.mock(CallableStatement.class);
        Connection conn = Mockito.mock(Connection.class);
        when(cs.getConnection()).thenReturn(conn);
        CallableQuery cq = new CallableQuery(cs);
        // Integer is neither a bean (Number subclass) nor a Map → unsupported path.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> cq.setParameters(Integer.valueOf(42)));
        assertTrue(ex.getMessage().contains("Unsupported parameter type for name-based binding"));
        verify(cs).close();
    }

    @Test
    public void testSetParameters_EntityInvalidParam_Throws() throws SQLException {
        SimpleTestBean bean = new SimpleTestBean();
        assertThrows(IllegalArgumentException.class, () -> callableQuery.setParameters(bean, java.util.List.of("nonExistent")));
    }

    // null parameters → IllegalArgumentException — L1736 (fresh instance; checkArgNotNull may close)
    @Test
    public void testSetParameters_ByObject_NullParameters() throws SQLException {
        CallableStatement cs = Mockito.mock(CallableStatement.class);
        Connection conn = Mockito.mock(Connection.class);
        when(cs.getConnection()).thenReturn(conn);
        CallableQuery cq = new CallableQuery(cs);
        assertThrows(IllegalArgumentException.class, () -> cq.setParameters((Object) null));
    }

    // A non-bean entity must close the query before the IAE, like every other failure of this method
    // (and like NamedQuery.setParameters(Object, Collection)); it previously leaked the open statement.
    @Test
    public void testSetParameters_EntityNotBean_ClosesQuery() throws SQLException {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> callableQuery.setParameters(Integer.valueOf(42), java.util.List.of("value")));

        verify(callableStatement).close();
        assertThrows(IllegalStateException.class, () -> callableQuery.executeAndGetOutParameters());
        assertTrue(ex.getMessage().contains("Unsupported parameter type"));
    }

    // Regression: setParameters(entity, names) resolved the bean metadata before its cleanup block, so an entity class with
    // invalid property metadata threw without closing the query. setParameters(Object) resolves the metadata of a bean in
    // its own binding loop, inside the cleanup block as well.
    @Test
    public void testSetParameters_EntityInvalidBeanMetadata_ClosesQuery() throws SQLException {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> callableQuery.setParameters(new AbstractQueryStreamTest.BlankPaddedColumnBean(), List.of("name")));

        assertTrue(ex.getMessage().contains("whitespace"));
        assertTrue(callableQuery.isClosed);
        verify(callableStatement).close();
        verify(callableStatement, never()).setString(ArgumentMatchers.anyString(), ArgumentMatchers.any());

        final CallableStatement byObjectStatement = Mockito.mock(CallableStatement.class);
        final CallableQuery byObjectQuery = new CallableQuery(byObjectStatement);

        assertThrows(IllegalArgumentException.class, () -> byObjectQuery.setParameters(new AbstractQueryStreamTest.BlankPaddedColumnBean()));
        assertTrue(byObjectQuery.isClosed);
        verify(byObjectStatement).close();
    }

    // A custom Collection of names runs user code when it is copied (toArray). The copy ran before the cleanup block, so a
    // failing collection left the statement (and a data-source query's connection) open.
    @Test
    public void testSetParameters_EntityWithFailingNameCollection_ClosesQuery() throws SQLException {
        final RuntimeException copyFailure = new RuntimeException("toArray failed");
        final java.util.Collection<String> names = new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<String> iterator() {
                throw copyFailure;
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public Object[] toArray() {
                throw copyFailure;
            }
        };

        final RuntimeException thrown = assertThrows(RuntimeException.class, () -> callableQuery.setParameters(new SimpleTestBean(), names));

        assertSame(copyFailure, thrown);
        assertTrue(callableQuery.isClosed);
        verify(callableStatement).close();
    }

    // --- setParameters(Map) throws → close() called (L1522-1524) ---

    @Test
    public void testSetParameters_ClosesOnException() throws SQLException {
        Map<String, Object> params = new HashMap<>();
        params.put("key", "value");
        doThrow(new SQLException("boom")).when(callableStatement).setString("key", "value");
        assertThrows(SQLException.class, () -> callableQuery.setParameters(params));
        verify(callableStatement).close();
    }

    @Test
    public void testSetParameters_ClosesOnError() throws SQLException {
        final Map<String, Object> params = new HashMap<>();
        params.put("key", "value");
        final AssertionError bindingError = new AssertionError("boom");
        doThrow(bindingError).when(callableStatement).setString("key", "value");

        assertSame(bindingError, assertThrows(AssertionError.class, () -> callableQuery.setParameters(params)));
        verify(callableStatement).close();
    }

    @Test
    public void testSetParametersPreservesBindingFailureWhenCloseHandlerThrows() throws SQLException {
        final Map<String, Object> params = Map.of("key", "value");
        final SQLException bindingFailure = new SQLException("binding failed");
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        doThrow(bindingFailure).when(callableStatement).setString("key", "value");
        callableQuery.onClose(() -> {
            throw closeFailure;
        });

        final SQLException thrown = assertThrows(SQLException.class, () -> callableQuery.setParameters(params));

        assertSame(bindingFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    @Test
    public void testRegisterOutParameter_ReplacesExistingNamedParameter() throws SQLException {
        when(callableStatement.execute()).thenReturn(true);

        callableQuery.registerOutParameter("total", Types.INTEGER);
        callableQuery.registerOutParameter("total", Types.DECIMAL, 2);

        Boolean isResultSet = callableQuery.executeThenApply((stmt, outParams, firstResultSet) -> {
            assertSame(callableStatement, stmt);
            assertEquals(1, outParams.size());
            assertEquals("total", outParams.get(0).parameterName());
            assertEquals(Types.DECIMAL, outParams.get(0).sqlType());
            assertEquals(2, outParams.get(0).scale());
            return firstResultSet;
        });

        assertTrue(isResultSet);
        verify(callableStatement).registerOutParameter("total", Types.INTEGER);
        verify(callableStatement).registerOutParameter("total", Types.DECIMAL, 2);
        verify(callableStatement).execute();
    }

    // --- registerOutParameter(int, int) – by index with int sqlType (L1602) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SqlType() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(1, Types.INTEGER);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(1, Types.INTEGER);
    }

    // --- registerOutParameter(int, int, int) – by index with scale (L1637) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SqlTypeAndScale() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(2, Types.DECIMAL, 4);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(2, Types.DECIMAL, 4);
    }

    // --- registerOutParameter(int, int, String) – by index with typeName (L1675) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SqlTypeAndTypeName() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(3, Types.STRUCT, "MY_STRUCT");
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(3, Types.STRUCT, "MY_STRUCT");
    }

    // --- registerOutParameter(String, int, String) – by name with typeName (L1772) ---

    @Test
    public void testRegisterOutParameter_ByName_SqlTypeAndTypeName() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter("result", Types.STRUCT, "SCHEMA.MY_TYPE");
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter("result", Types.STRUCT, "SCHEMA.MY_TYPE");
    }

    // --- registerOutParameter(int, SQLType) – by index with SQLType (L1800) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SQLType() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(1, JDBCType.INTEGER);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(1, JDBCType.INTEGER);
    }

    // --- registerOutParameter(int, SQLType, int) – by index with SQLType and scale (L1829) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SQLTypeAndScale() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(2, JDBCType.DECIMAL, 2);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(2, JDBCType.DECIMAL, 2);
    }

    // --- registerOutParameter(int, SQLType, String) – by index with SQLType and typeName (L1858) ---

    @Test
    public void testRegisterOutParameter_ByIndex_SQLTypeAndTypeName() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter(3, JDBCType.STRUCT, "MY_STRUCT");
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(3, JDBCType.STRUCT, "MY_STRUCT");
    }

    // --- registerOutParameter(String, SQLType) – by name with SQLType (L1886) ---

    @Test
    public void testRegisterOutParameter_ByName_SQLType() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter("total", JDBCType.INTEGER);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter("total", JDBCType.INTEGER);
    }

    // --- registerOutParameter(String, SQLType, int) – by name with SQLType and scale (L1915) ---

    @Test
    public void testRegisterOutParameter_ByName_SQLTypeAndScale() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter("price", JDBCType.DECIMAL, 2);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter("price", JDBCType.DECIMAL, 2);
    }

    // --- registerOutParameter(String, SQLType, String) – by name with SQLType and typeName (L1945) ---

    @Test
    public void testRegisterOutParameter_ByName_SQLTypeAndTypeName() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameter("obj", JDBCType.STRUCT, "MY_TYPE");
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter("obj", JDBCType.STRUCT, "MY_TYPE");
    }

    // --- registerOutParameter by index replacement (L2078 PC) ---

    @Test
    public void testRegisterOutParameter_ReplacesExistingIndexedParameter() throws SQLException {
        when(callableStatement.execute()).thenReturn(true);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        callableQuery.registerOutParameter(1, Types.DECIMAL, 2);

        Boolean isResultSet = callableQuery.executeThenApply((stmt, outParams, firstResultSet) -> {
            assertSame(callableStatement, stmt);
            assertEquals(1, outParams.size());
            assertEquals(1, outParams.get(0).parameterIndex());
            assertEquals(Types.DECIMAL, outParams.get(0).sqlType());
            assertEquals(2, outParams.get(0).scale());
            return firstResultSet;
        });

        assertTrue(isResultSet);
        verify(callableStatement).registerOutParameter(1, Types.INTEGER);
        verify(callableStatement).registerOutParameter(1, Types.DECIMAL, 2);
        verify(callableStatement).execute();
    }

    @Test
    public void testRegisterOutParameter_SQLTypeRejectsNullVendorTypeNumber() {
        SQLType sqlType = new SQLType() {
            @Override
            public String getName() {
                return "NULL_VENDOR";
            }

            @Override
            public String getVendor() {
                return "test";
            }

            @Override
            public Integer getVendorTypeNumber() {
                return null;
            }
        };

        assertThrows(IllegalArgumentException.class, () -> callableQuery.registerOutParameter(1, sqlType));
    }

    @Test
    public void testRegisterOutParameters_WithContextObject() throws SQLException {
        List<String> names = List.of("first", "second");

        CallableQuery result = callableQuery.registerOutParameters(names, (query, value) -> {
            query.registerOutParameter(value.get(0), Types.INTEGER);
            query.registerOutParameter(value.get(1), Types.VARCHAR);
        });

        assertNotNull(result);
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter("first", Types.INTEGER);
        verify(callableStatement).registerOutParameter("second", Types.VARCHAR);
    }

    // --- registerOutParameters(ParametersSetter) happy path (L1984, L1986, L1987, L1993) ---

    @Test
    public void testRegisterOutParameters_Consumer_HappyPath() throws SQLException {
        CallableQuery result = callableQuery.registerOutParameters(q -> q.registerOutParameter(1, Types.INTEGER));
        assertSame(callableQuery, result);
        verify(callableStatement).registerOutParameter(1, Types.INTEGER);
    }

    @Test
    public void testRegisterOutParameters_NullSetter() {
        assertThrows(IllegalArgumentException.class, () -> callableQuery.registerOutParameters((Jdbc.ParametersSetter<? super CallableQuery>) null));
    }

    @Test
    public void testRegisterOutParameters_ClosesStatementOnFailure() throws SQLException {
        assertThrows(SQLException.class, () -> callableQuery.registerOutParameters(query -> {
            throw new SQLException("boom");
        }));

        verify(callableStatement).close();
    }

    // --- registerOutParameters(T, BiParametersSetter) exception closes query (L2047) ---

    @Test
    public void testRegisterOutParameters_BiSetter_ClosesOnException() throws SQLException {
        assertThrows(RuntimeException.class, () -> callableQuery.registerOutParameters("ctx", (q, ctx) -> {
            throw new RuntimeException("error");
        }));
        verify(callableStatement).close();
    }

    @Test
    public void testSetParameters_EntityWithNullParameterName_ThrowsIAEAndClosesQuery() throws SQLException {
        final SimpleTestBean bean = new SimpleTestBean();
        bean.setName("Alice");

        assertThrows(IllegalArgumentException.class, () -> callableQuery.setParameters(bean, java.util.Collections.singletonList(null)));
        assertTrue(callableQuery.isClosed);
        verify(callableStatement).close();
        verify(callableStatement, never()).setString(ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", " ", "   ", "\t", "\t\n" })
    public void testRegisterOutParameter_EmptyOrNullParameterName_ThrowsIAEAndClosesQuery(final String badName) throws SQLException {
        for (int overload = 0; overload < 6; overload++) {
            final CallableStatement cs = Mockito.mock(CallableStatement.class);
            final CallableQuery cq = new CallableQuery(cs);
            final int currentOverload = overload;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                switch (currentOverload) {
                    case 0 -> cq.registerOutParameter(badName, Types.INTEGER);
                    case 1 -> cq.registerOutParameter(badName, Types.DECIMAL, 2);
                    case 2 -> cq.registerOutParameter(badName, Types.STRUCT, "MY_TYPE");
                    case 3 -> cq.registerOutParameter(badName, JDBCType.INTEGER);
                    case 4 -> cq.registerOutParameter(badName, JDBCType.DECIMAL, 2);
                    default -> cq.registerOutParameter(badName, JDBCType.STRUCT, "MY_TYPE");
                }
            });

            assertTrue(thrown.getMessage().contains("'parameterName' can't be null or blank"), thrown.getMessage());
            assertTrue(cq.isClosed);
            verify(cs).close();
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt());
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt());
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyString());
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.any(SQLType.class));
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.any(SQLType.class), ArgumentMatchers.anyInt());
            verify(cs, never()).registerOutParameter(ArgumentMatchers.anyString(), ArgumentMatchers.any(SQLType.class), ArgumentMatchers.anyString());
        }
    }

    private static class SimpleTestBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // An erased Object-typed bean property: only an InputStream/Reader value switches to stream binding (as NamedQuery
    // does); any other value keeps ObjectType, i.e. setObject, so the driver's own mapping applies.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void setParameters_beanObjectProperty_bindsStreamAsStreamAndOtherValuesWithSetObject(final boolean selectedNames) throws SQLException {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Reader reader = new StringReader("abc");
        final Map<String, Object> map = new HashMap<>(Map.of("k", "v"));
        final List<String> list = List.of("a", "b");

        for (final Object value : new Object[] { input, reader, map, list }) {
            final ObjectPayloadBean bean = new ObjectPayloadBean();
            bean.setPayload(value);

            if (selectedNames) {
                callableQuery.setParameters(bean, List.of("payload"));
            } else {
                callableQuery.setParameters(bean);
            }
        }

        verify(callableStatement).setBinaryStream("payload", input);
        verify(callableStatement).setCharacterStream("payload", reader);
        verify(callableStatement).setObject("payload", map);
        verify(callableStatement).setObject("payload", list);
        verify(callableStatement, never()).setObject("payload", input);
        verify(callableStatement, never()).setObject("payload", reader);
    }

    public static class ObjectPayloadBean {
        private Object payload;

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    public static class CloseablePayloadBean {
        private java.io.Closeable payload;

        public java.io.Closeable getPayload() {
            return payload;
        }

        public void setPayload(final java.io.Closeable payload) {
            this.payload = payload;
        }
    }

    public static class GenericPayloadBean<T> {
        private T payload;

        public T getPayload() {
            return payload;
        }

        public void setPayload(final T payload) {
            this.payload = payload;
        }
    }

    // A property declared as another supertype of a stream (Closeable) or as a type variable has a built-in ObjectType of its
    // own, not the instance registered for Object.class: its stream used to go to setObject, while the same value held by an
    // Object-typed property was bound as a stream. Other values of such a property are still passed to setObject.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void setParameters_beanStreamSupertypeProperty_bindsStreamAsStreamAndOtherValuesWithSetObject(final boolean selectedNames) throws SQLException {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Reader reader = new StringReader("abc");
        final java.io.Closeable other = () -> {
        };

        for (final boolean generic : new boolean[] { false, true }) {
            final CallableStatement cs = Mockito.mock(CallableStatement.class);
            final CallableQuery cq = new CallableQuery(cs);

            for (final Object value : new Object[] { input, reader, other }) {
                final Object bean;

                if (generic) {
                    final GenericPayloadBean<Object> genericBean = new GenericPayloadBean<>();
                    genericBean.setPayload(value);
                    bean = genericBean;
                } else {
                    final CloseablePayloadBean closeableBean = new CloseablePayloadBean();
                    closeableBean.setPayload((java.io.Closeable) value);
                    bean = closeableBean;
                }

                if (selectedNames) {
                    cq.setParameters(bean, List.of("payload"));
                } else {
                    cq.setParameters(bean);
                }
            }

            verify(cs).setBinaryStream("payload", input);
            verify(cs).setCharacterStream("payload", reader);
            verify(cs).setObject("payload", other);
            verify(cs, never()).setObject("payload", input);
            verify(cs, never()).setObject("payload", reader);
        }
    }

    // A name listed twice whose value is a stream held by a stream-supertype property is read and bound once, as for a
    // stream-typed property: bound with setObject (through the property's ObjectType), it was bound twice.
    @Test
    void setParameters_beanStreamSupertypeProperty_bindsARepeatedNameOnce() throws SQLException {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final CloseablePayloadBean bean = new CloseablePayloadBean();
        bean.setPayload(input);

        callableQuery.setParameters(bean, List.of("payload", "payload"));

        verify(callableStatement, Mockito.times(1)).setBinaryStream("payload", input);
        verify(callableStatement, never()).setObject(ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    public static final class CustomTypedPayloadBean {
        static {
            com.landawn.abacus.type.TypeFactory.registerType(new RecordingPayloadType());
        }

        private Object payload;

        @com.landawn.abacus.annotation.Type(name = "CallableQueryParameterBindingRecordingPayload")
        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    /** A custom handler declared for an Object-typed property: it binds every value itself, streams included. */
    private static final class RecordingPayloadType extends com.landawn.abacus.type.AbstractType<Object> {
        RecordingPayloadType() {
            super("CallableQueryParameterBindingRecordingPayload");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : "custom:" + x.getClass().getSimpleName();
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }

        @Override
        public void set(final CallableStatement stmt, final String parameterName, final Object x) throws SQLException {
            stmt.setString(parameterName, stringOf(x));
        }
    }

    // A custom @Type handler of an Object-typed property keeps binding a stream itself: the stream rule applies to the
    // built-in ObjectType only.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void setParameters_beanCustomTypedObjectProperty_keepsItsHandlerForStreams(final boolean selectedNames) throws SQLException {
        final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
        final CustomTypedPayloadBean bean = new CustomTypedPayloadBean();
        bean.setPayload(input);

        if (selectedNames) {
            callableQuery.setParameters(bean, List.of("payload"));
        } else {
            callableQuery.setParameters(bean);
        }

        verify(callableStatement).setString("payload", "custom:ByteArrayInputStream");
        verify(callableStatement, never()).setBinaryStream(ArgumentMatchers.anyString(), ArgumentMatchers.any(InputStream.class));
        verify(callableStatement, never()).setObject(ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    public static class NameAndAgeBean {
        private String name = "n";
        private int age = 3;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public int getAge() {
            return age;
        }

        public void setAge(final int age) {
            this.age = age;
        }
    }

    public static class FailingGetterBean {
        static final IllegalStateException GETTER_FAILURE = new IllegalStateException("getter failed");

        public String getName() {
            throw GETTER_FAILURE;
        }

        public void setName(final String name) {
            // write-only for the test
        }
    }

    // setParameters(Object) binds a bean in its own loop: a driver rejecting a property name (the name is no parameter of the
    // procedure) closes the query and keeps that SQLException primary, also when the close fails (attached as suppressed).
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void setParameters_byObjectBean_driverRejectingAPropertyNameClosesTheQuery(final boolean closeFails) throws SQLException {
        final CallableStatement cs = Mockito.mock(CallableStatement.class);
        final SQLException rejected = new SQLException("no such parameter");
        final LinkageError closeFailure = new LinkageError("close failed");
        Mockito.doThrow(rejected).when(cs).setString(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
        Mockito.doThrow(rejected).when(cs).setInt(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt());

        if (closeFails) {
            Mockito.doThrow(closeFailure).when(cs).close();
        }

        final java.util.concurrent.atomic.AtomicInteger handlerRuns = new java.util.concurrent.atomic.AtomicInteger();
        final CallableQuery cq = new CallableQuery(cs).closeAfterExecution(false).onClose(handlerRuns::incrementAndGet);

        final SQLException thrown = assertThrows(SQLException.class, () -> cq.setParameters(new NameAndAgeBean()));

        assertSame(rejected, thrown);
        assertTrue(cq.isClosed);
        assertEquals(1, handlerRuns.get());
        verify(cs).close();
        // The first rejected property ends the binding: exactly one named setter was called.
        assertEquals(1, Mockito.mockingDetails(cs).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().startsWith("set")).count());

        if (closeFails) {
            assertTrue(java.util.Arrays.asList(thrown.getSuppressed()).contains(closeFailure));
        } else {
            assertEquals(0, thrown.getSuppressed().length);
        }
    }

    // A failing getter of the bean closes the query the same way and stays primary; nothing was bound.
    @Test
    void setParameters_byObjectBean_failingGetterClosesTheQuery() throws SQLException {
        final CallableStatement cs = Mockito.mock(CallableStatement.class);
        final CallableQuery cq = new CallableQuery(cs);

        final Throwable thrown = assertThrows(Throwable.class, () -> cq.setParameters(new FailingGetterBean()));

        Throwable root = thrown;
        while (root != FailingGetterBean.GETTER_FAILURE && root.getCause() != null) {
            root = root.getCause();
        }
        assertSame(FailingGetterBean.GETTER_FAILURE, root);
        assertTrue(cq.isClosed);
        verify(cs).close();
        verify(cs, never()).setString(ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // A successful bean binding leaves the query open and binds each property once, by its property name.
    @Test
    void setParameters_byObjectBean_bindsEveryPropertyByNameAndStaysOpen() throws SQLException {
        assertSame(callableQuery, callableQuery.setParameters(new NameAndAgeBean()));

        verify(callableStatement).setString("name", "n");
        verify(callableStatement).setInt("age", 3);
        assertFalse(callableQuery.isClosed);
        verify(callableStatement, never()).close();
    }

    @Test
    void crossThreadSharedStreamDoesNotCloseTransactionalCallableQuery() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall("{call p(?, ?)}")).thenReturn(stmt);
        when(conn.getAutoCommit()).thenReturn(true);

        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final CallableQuery query = JdbcUtil.prepareCallableQuery(ds, "{call p(?, ?)}");
            final ByteArrayInputStream shared = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
            final AliasedStreamBean bean = new AliasedStreamBean(shared);

            final AtomicReference<Throwable> mapErr = new AtomicReference<>();
            final AtomicReference<Throwable> beanErr = new AtomicReference<>();
            final AtomicReference<Throwable> subsetErr = new AtomicReference<>();

            final Thread other = new Thread(() -> {
                mapErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(Map.of("a", shared, "b", shared))));
                beanErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(bean)));
                subsetErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(bean, List.of("a", "b"))));
            }, "callable-non-owner");
            other.start();
            other.join();

            assertTrue(mapErr.get() instanceof IllegalStateException);
            assertTrue(beanErr.get() instanceof IllegalStateException);
            assertTrue(subsetErr.get() instanceof IllegalStateException);
            assertEquals(3, shared.available());
            assertFalse(query.isClosed);
            verify(stmt, never()).close();
            verify(stmt, never()).clearParameters();

            // Owner thread can still execute cleanly.
            query.execute();
            tran.commit();
        }
    }

    @Test
    void postTransactionSharedStreamKeepsReusableCallableQueryOpen() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall("{call p(?, ?)}")).thenReturn(stmt);
        when(conn.getAutoCommit()).thenReturn(true);

        final CallableQuery query;
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            query = JdbcUtil.prepareCallableQuery(ds, "{call p(?, ?)}").closeAfterExecution(false);
            tran.commit();
        }

        final ByteArrayInputStream shared = new ByteArrayInputStream(new byte[] { 4, 5 });
        assertThrows(IllegalStateException.class, () -> query.setParameters(Map.of("a", shared, "b", shared)));
        assertEquals(2, shared.available());
        assertFalse(query.isClosed);
        verify(stmt, never()).close();
    }

    @Test
    void intAndLongStreamOverloadsDispatchToMatchingCallableStatementMethods() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final InputStream ascii = new ByteArrayInputStream(new byte[] { 65, 66 });
        final InputStream bin = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Reader chars = new StringReader("hi");

        try (CallableQuery query = new CallableQuery(stmt)) {
            query.setAsciiStream("a1", ascii, 2);
            query.setAsciiStream("a2", ascii, 2L);
            query.setBinaryStream("b1", bin, 2);
            query.setBinaryStream("b2", bin, 2L);
            query.setCharacterStream("c1", chars, 2);
            query.setCharacterStream("c2", chars, 2L);
        }

        verify(stmt).setAsciiStream("a1", ascii, 2);
        verify(stmt).setAsciiStream("a2", ascii, 2L);
        verify(stmt).setBinaryStream("b1", bin, 2);
        verify(stmt).setBinaryStream("b2", bin, 2L);
        verify(stmt).setCharacterStream("c1", chars, 2);
        verify(stmt).setCharacterStream("c2", chars, 2L);
    }

    @Test
    void nullParameterNamesToSetClosesQueryOnce() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final AliasedStreamBean bean = new AliasedStreamBean(new ByteArrayInputStream(new byte[0]));
        final CallableQuery query = new CallableQuery(stmt);

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, (Collection<String>) null));
        verify(stmt, times(1)).close();
    }

    @Test
    void bindingReorderedArgumentsKeepsANonRepeatedReaderLazy() throws SQLException {
        final StringReader text = new StringReader("sample");
        try (CallableQuery query = new CallableQuery(callableStatement)) {
            query.bindArguments(new Object[] { text, 17 }, new int[] { 1, 0 }, new String[] { "number", "text" });
            verify(callableStatement).setInt("number", 17);
            verify(callableStatement).setCharacterStream("text", text);
        }
    }

    @Test
    void holderWrappedStreams_aliasedAndDeduplicatedAcrossBeanMapAndBindArguments() throws Exception {
        // 1) setParameters(bean, names): two properties sharing the same InputStream wrapped in Optional
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("callable-shared".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean, List.of("jdkOptStream", "secondOptStream"));
            }

            assertEquals("callable-shared", captured.get("jdkOptStream"));
            assertEquals("callable-shared", captured.get("secondOptStream"));
        }

        // 2) setParameters(bean, names) with duplicate name deduplicates holder-wrapped stream in boundStreamNames
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final InputStream stream = new ByteArrayInputStream("callable-once".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(stream));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean, List.of("jdkOptStream", "jdkOptStream"));
            }

            verify(cs, times(1)).setBinaryStream(eq("jdkOptStream"), any(InputStream.class));
        }

        // 3) setParameters(Map) with shared stream wrapped in Optional and u.Nullable
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("map-shared".getBytes(StandardCharsets.UTF_8));
            final Map<String, Object> params = new LinkedHashMap<>();
            params.put("a", Optional.of(shared));
            params.put("b", u.Nullable.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(params);
            }

            assertEquals("map-shared", captured.get("a"));
            assertEquals("map-shared", captured.get("b"));
        }

        // 4) setParameters(Object) single-arg bean binding with shared stream wrapped in Optional
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("bean-all-props".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));
            bean.setOptObjStream(Optional.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean);
            }

            assertEquals("bean-all-props", captured.get("jdkOptStream"));
            assertEquals("bean-all-props", captured.get("secondOptStream"));
            assertEquals("bean-all-props", captured.get("optObjStream"));
        }

        // 5) bindArguments with aliased and non-aliased holder-wrapped streams
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("cq-bindargs-shared".getBytes(StandardCharsets.UTF_8));
            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.bindArguments(new Object[] { Optional.of(shared), Holder.of(shared) }, new int[] { 0, 1 }, new String[] { "p1", "p2" });
            }
            assertEquals(Map.of("p1", "cq-bindargs-shared", "p2", "cq-bindargs-shared"), captured);

            final CallableStatement cs2 = mock(CallableStatement.class);
            final Reader reader = new StringReader("cq-bindargs-single");
            try (CallableQuery cq = new CallableQuery(cs2)) {
                cq.bindArguments(new Object[] { u.Optional.of(reader), 42 }, new int[] { 0, 1 }, new String[] { "r", "n" });
            }
            verify(cs2).setCharacterStream("r", reader);
            verify(cs2).setInt("n", 42);
        }
    }

    @Test
    void objectTypedReaderStillUsesCharacterStreamBinding() throws SQLException {
        final StringReader text = new StringReader("sample");
        Jdbc.setTypedParameter(callableStatement, "text", Type.of(Object.class), text);
        verify(callableStatement).setCharacterStream("text", text);
    }

    @Test
    void setObjectByNameUnwrapsBuiltInHoldersAndObjectTypedStreams() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final InputStream binary = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
        final Reader text = new StringReader("xyz");
        try (CallableQuery cq = new CallableQuery(cs)) {
            assertSame(cq, cq.setObject("optStr", Optional.of("hello")));
            assertSame(cq, cq.setObject("optEmpty", Optional.empty()));
            assertSame(cq, cq.setObject("holderInt", Holder.of(42), Type.of("Holder<Integer>")));
            assertSame(cq, cq.setObject("objStream", binary, Type.of(Object.class)));
            assertSame(cq, cq.setObject("objReader", text, Type.of(Object.class)));
        }
        verify(cs).setString("optStr", "hello");
        verify(cs).setObject("optEmpty", null);
        verify(cs).setInt("holderInt", 42);
        verify(cs).setBinaryStream("objStream", binary);
        verify(cs).setCharacterStream("objReader", text);
    }

    // ============================================================================
    // Duplicate stream selections in setParameters(bean, names)
    // ============================================================================

    @Test
    void duplicateSelectionsPreserveCompleteValuesWithAnEagerDriver() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final AtomicReference<byte[]> binaryValue = new AtomicReference<>();
        final AtomicReference<String> textValue = new AtomicReference<>();
        doAnswer(call -> {
            binaryValue.set(call.getArgument(1, InputStream.class).readAllBytes());
            return null;
        }).when(statement).setBinaryStream(eq("input"), any(InputStream.class));
        doAnswer(call -> {
            final StringWriter writer = new StringWriter();
            call.getArgument(1, Reader.class).transferTo(writer);
            textValue.set(writer.toString());
            return null;
        }).when(statement).setCharacterStream(eq("text"), any(Reader.class));

        final TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2, 3 });
        final TrackingReader text = new TrackingReader("a\u03b2c");
        final StreamBean bean = new StreamBean(input, text);
        try (CallableQuery query = new CallableQuery(statement)) {
            assertSame(query, query.setParameters(bean, List.of("input", "text", "input", "text", "input")));
            assertArrayEquals(new byte[] { 1, 2, 3 }, binaryValue.get());
            assertEquals("a\u03b2c", textValue.get());
        }
        assertFalse(input.closed);
        assertFalse(text.closed);
    }

    @Test
    void duplicateSelectionsKeepDeferredBindingsLazyAndCallerOwned() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final TrackingInputStream input = new TrackingInputStream(new byte[] { 4, 5 });
        final TrackingReader text = new TrackingReader("deferred");
        final StreamBean bean = new StreamBean(input, text);
        try (CallableQuery query = new CallableQuery(statement)) {
            query.setParameters(bean, List.of("input", "input", "text", "text"));
            verify(statement).setBinaryStream("input", input);
            verify(statement).setCharacterStream("text", text);
            assertEquals(2, input.available());
            assertEquals('d', text.read());
        }
        assertFalse(input.closed);
        assertFalse(text.closed);
    }

    @Test
    void duplicateSelectionDoesNotOpenUnusedStreamsFromAGetter() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final OpeningStreamBean bean = new OpeningStreamBean();
        try (CallableQuery query = new CallableQuery(statement)) {
            query.setParameters(bean, List.of("input", "input", "input"));
            assertEquals(1, bean.getterCalls);
            verify(statement).setBinaryStream("input", bean.openedInput);
            assertEquals(1, bean.openedInput.available());
        }
        assertFalse(bean.openedInput.closed);
    }

    @Test
    void separateBindingCallsCanReplaceAStreamValue() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final OpeningStreamBean bean = new OpeningStreamBean();
        try (CallableQuery query = new CallableQuery(statement)) {
            query.setParameters(bean, List.of("input", "input"));
            final InputStream first = bean.openedInput;
            query.setParameters(bean, List.of("input", "input"));
            assertEquals(2, bean.getterCalls);
            verify(statement).setBinaryStream("input", first);
            verify(statement).setBinaryStream("input", bean.openedInput);
        }
    }

    @Test
    void duplicateScalarSelectionsStillReadAndBindEveryValueAlongsideStreams() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2 });
        final ScalarAndStreamBean bean = new ScalarAndStreamBean();
        bean.setInput(input);

        try (CallableQuery query = new CallableQuery(statement)) {
            query.setParameters(bean, List.of("input", "sequence", "sequence", "input", "sequence"));
            assertEquals(3, bean.scalarGetterCalls);
            verify(statement).setString("sequence", "value-1");
            verify(statement).setString("sequence", "value-2");
            verify(statement).setString("sequence", "value-3");
            verify(statement).setBinaryStream("input", input);
        }
        assertFalse(input.closed);
    }

    @Test
    void duplicateCustomTypeSelectionsStillInvokeEveryGetterAndSetter() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final TrackingInputStream input = new TrackingInputStream(new byte[] { 4, 5, 6 });
        final CustomStreamBean bean = new CustomStreamBean();
        bean.setInput(input);

        try (CallableQuery query = new CallableQuery(statement)) {
            query.setParameters(bean, List.of("input", "input", "input"));
            assertEquals(3, bean.getterCalls);
            verify(statement, times(3)).setBinaryStream("input", input);
            assertEquals(3, input.available());
        }
        assertFalse(input.closed);
    }

    public static class AliasedStreamBean {
        private final InputStream stream;

        public AliasedStreamBean(final InputStream stream) {
            this.stream = stream;
        }

        public InputStream getA() {
            return stream;
        }

        public void setA(final InputStream ignored) {
            // Bean marker setter
        }

        public InputStream getB() {
            return stream;
        }

        public void setB(final InputStream ignored) {
            // Bean marker setter
        }
    }

    public static final class StreamBean {
        private InputStream input;
        private Reader text;

        public StreamBean() {
        }

        StreamBean(final InputStream input, final Reader text) {
            this.input = input;
            this.text = text;
        }

        public InputStream getInput() {
            return input;
        }

        public void setInput(final InputStream input) {
            this.input = input;
        }

        public Reader getText() {
            return text;
        }

        public void setText(final Reader text) {
            this.text = text;
        }
    }

    public static final class OpeningStreamBean {
        int getterCalls;
        TrackingInputStream openedInput;

        public InputStream getInput() {
            getterCalls++;
            openedInput = new TrackingInputStream(new byte[] { 7 });
            return openedInput;
        }

        public void setInput(final InputStream input) {
        }
    }

    public static final class ScalarAndStreamBean {
        private InputStream input;
        int scalarGetterCalls;

        public InputStream getInput() {
            return input;
        }

        public void setInput(final InputStream input) {
            this.input = input;
        }

        public String getSequence() {
            return "value-" + ++scalarGetterCalls;
        }

        public void setSequence(final String sequence) {
        }
    }

    public static final class CustomStreamBean {
        static {
            TypeFactory.registerType(new CustomStreamType());
        }

        // A distinct backing-field name forces this fixture through the observable property getter.
        private InputStream sourceInput;
        int getterCalls;

        @com.landawn.abacus.annotation.Type(name = "CallableQuerySelectionCustomStream")
        public InputStream getInput() {
            getterCalls++;
            return sourceInput;
        }

        public void setInput(final InputStream input) {
            sourceInput = input;
        }
    }

    private static final class CustomStreamType extends AbstractType<InputStream> {
        CustomStreamType() {
            super("CallableQuerySelectionCustomStream");
        }

        @Override
        public Class<InputStream> javaType() {
            return InputStream.class;
        }

        @Override
        public String stringOf(final InputStream input) {
            return input == null ? null : "custom-stream";
        }

        @Override
        public InputStream valueOf(final String str) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void set(final CallableStatement statement, final String name, final InputStream input) throws SQLException {
            statement.setBinaryStream(name, input);
        }
    }

    private static final class TrackingInputStream extends ByteArrayInputStream {
        boolean closed;

        TrackingInputStream(final byte[] value) {
            super(value);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static final class TrackingReader extends StringReader {
        boolean closed;

        TrackingReader(final String value) {
            super(value);
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }

    public static class HolderStreamBean {
        private Optional<InputStream> jdkOptStream;
        private Optional<InputStream> secondOptStream;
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

        public Optional<Object> getOptObjStream() {
            return optObjStream;
        }

        public void setOptObjStream(final Optional<Object> optObjStream) {
            this.optObjStream = optObjStream;
        }
    }
}
