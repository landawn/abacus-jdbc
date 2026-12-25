package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcUtilStreamBindingTest.EncodedInput;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u;

class AbstractQueryParameterBindingTest extends AbstractQueryTestSupport {

    @Test
    void setParametersFrom_emptyArraysAtLastIndex_doNotBindOrOverflow() throws SQLException {
        try (TestQuery q = query) {
            assertSame(q, q.setParametersFrom(Integer.MAX_VALUE, new long[0]));
            assertSame(q, q.setParametersFrom(Integer.MAX_VALUE, new String[0]));
            verify(preparedStatement, never()).setLong(anyInt(), anyLong());
            verify(preparedStatement, never()).setString(anyInt(), org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    void setParametersFrom_arrayOverloads_typedUntypedTypeLookupFailureAndEmpty() throws SQLException {
        // 1) byte[][] has component type byte[].class (in stmtParameterClasses) -> null uses typed setBytes(2, null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final byte[] payload = new byte[] { 1, 2, 3 };
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setParametersFrom(1, new byte[][] { payload, null });
            }
            verify(ps).setBytes(1, payload);
            verify(ps).setBytes(2, null);
            verify(ps, never()).setObject(eq(2), any());
        }

        // 2) Integer[][] has component type Integer[].class (NOT in stmtParameterClasses) -> null uses untyped setObject(2, null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setParametersFrom(1, new Integer[][] { new Integer[] { 10, 20 }, null });
            }
            verify(ps).setString(eq(1), anyString());
            verify(ps).setObject(2, null);
            verify(ps, never()).setString(eq(2), any());
        }

        // 3) typeOrClose failure closes query and suppresses close-handler failure
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final IllegalArgumentException typeFailure = new IllegalArgumentException("broken BigDecimal type");
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                types.when(() -> Type.of(BigDecimal.class)).thenThrow(typeFailure);

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                        () -> pq.setParametersFrom(1, new BigDecimal[] { BigDecimal.ONE }));
                assertSame(typeFailure, thrown);
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            assertTrue(pq.isClosed);
            verify(ps).close();
        }

        // 4) Empty new Integer[0] is a no-op and does not close query or overflow start index
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            assertSame(pq, pq.setParametersFrom(1, new Integer[0]));
            assertSame(pq, pq.setParametersFrom(Integer.MAX_VALUE, new Integer[0]));
            assertFalse(pq.isClosed);
            verifyNoInteractions(ps);
            pq.close();
        }
    }

    @Test
    void setObject_untypedNull_preservesTheParameterIndex() throws SQLException {
        try (TestQuery q = query) {
            assertSame(q, q.setObject(3, null));
            verify(preparedStatement).setObject(3, null);
        }
    }

    @Test
    void setObjectForIndices_null_preservesOrderAndRepeatedIndices() throws SQLException {
        try (TestQuery q = query) {
            assertSame(q, q.setObjectForIndices(null, 3, 1, 3));
            final var order = inOrder(preparedStatement);
            order.verify(preparedStatement).setObject(3, null);
            order.verify(preparedStatement).setObject(1, null);
            order.verify(preparedStatement).setObject(3, null);
        }
    }

    @Test
    void dateAndTimeForIndices_utilDateOverloads_preserveJdbcValuesAndNulls() throws SQLException {
        final java.util.Date date = java.sql.Date.valueOf("2024-02-29");
        final java.util.Date time = java.sql.Time.valueOf("09:08:07");
        try (TestQuery q = query) {
            assertSame(q, q.setDateForIndices(date, 2, 4).setTimeForIndices(time, 3, 5));
            assertSame(q, q.setDateForIndices((java.util.Date) null, 6).setTimeForIndices((java.util.Date) null, 7));
            verify(preparedStatement).setDate(2, (java.sql.Date) date);
            verify(preparedStatement).setDate(4, (java.sql.Date) date);
            verify(preparedStatement).setTime(3, (java.sql.Time) time);
            verify(preparedStatement).setTime(5, (java.sql.Time) time);
            verify(preparedStatement).setDate(6, null);
            verify(preparedStatement).setTime(7, null);
        }
    }

    // Tests for setBoolean with defaultValueForNull
    @Test
    public void testSetBoolean_WithDefault_Null() throws SQLException {
        TestQuery result = query.setBoolean(1, (Boolean) null, true);
        assertSame(query, result);
        verify(preparedStatement).setBoolean(1, true);
    }

    @Test
    public void testSetBoolean_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setBoolean(1, Boolean.FALSE, true);
        assertSame(query, result);
        verify(preparedStatement).setBoolean(1, false);
    }

    // Tests for setByte with defaultValueForNull
    @Test
    public void testSetByte_Wrapper_Null() throws SQLException {
        TestQuery result = query.setByte(1, (Byte) null);
        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.TINYINT);
    }

    @Test
    public void testSetByte_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setByte(1, (Byte) (byte) 5);
        assertSame(query, result);
        verify(preparedStatement).setByte(1, (byte) 5);
    }

    // Tests for setShort with null
    @Test
    public void testSetShort_Wrapper_Null() throws SQLException {
        TestQuery result = query.setShort(1, (Short) null);
        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.SMALLINT);
    }

    @Test
    public void testSetShort_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setShort(1, (Short) (short) 100);
        assertSame(query, result);
        verify(preparedStatement).setShort(1, (short) 100);
    }

    @Test
    public void testSetShort_WithDefault_Null() throws SQLException {
        TestQuery result = query.setShort(1, (Short) null, (short) 0);
        assertSame(query, result);
        verify(preparedStatement).setShort(1, (short) 0);
    }

    @Test
    public void testSetShort_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setShort(1, (short) 7, (short) 0);
        assertSame(query, result);
        verify(preparedStatement).setShort(1, (short) 7);
    }

    // Tests for setInt with null wrapper
    @Test
    public void testSetInt_Wrapper_Null() throws SQLException {
        TestQuery result = query.setInt(1, (Integer) null);
        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.INTEGER);
    }

    @Test
    public void testSetInt_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setInt(1, (Integer) 42);
        assertSame(query, result);
        verify(preparedStatement).setInt(1, 42);
    }

    @Test
    public void testSetInt_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setInt(1, Integer.valueOf(7), 0);
        assertSame(query, result);
        verify(preparedStatement).setInt(1, 7);
    }

    @Test
    public void testSetInt_CharacterWrapper_NonNull() throws SQLException {
        TestQuery result = query.setInt(1, Character.valueOf('A'));
        assertSame(query, result);
        verify(preparedStatement).setInt(1, 'A');
    }

    // Tests for setLong with null wrapper
    @Test
    public void testSetLong_Wrapper_Null() throws SQLException {
        TestQuery result = query.setLong(1, (Long) null);
        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.BIGINT);
    }

    @Test
    public void testSetLong_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setLong(1, (Long) 1000L);
        assertSame(query, result);
        verify(preparedStatement).setLong(1, 1000L);
    }

    @Test
    public void testSetLong_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setLong(1, Long.valueOf(99L), -1L);
        assertSame(query, result);
        verify(preparedStatement).setLong(1, 99L);
    }

    // setLong(int, BigInteger) when stmt.setLong throws leaves the query open (consistent with null and setTimestamp)
    @Test
    public void testSetLong_BigInteger_WhenSetLongThrows_LeavesQueryOpen() throws SQLException {
        doThrow(new SQLException("setLong failed")).when(preparedStatement).setLong(anyInt(), anyLong());

        assertThrows(SQLException.class, () -> query.setLong(1, BigInteger.valueOf(42L)));
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    @Test
    public void testSetLongBigIntegerPreservesConversionFailureWhenCloseHandlerThrows() {
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        query.onClose(() -> {
            throw closeFailure;
        });

        final ArithmeticException thrown = assertThrows(ArithmeticException.class,
                () -> query.setLong(1, BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));

        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    // A BigInteger subclass overriding longValueExact() (e.g., Kotlin or sneaky throw) can throw an undeclared checked
    // exception during conversion. Conversion failures must close the query and stay primary over close handler failures.
    @Test
    public void testSetLongBigInteger_ConversionThrowsUndeclaredCheckedException_ClosesQueryAndPropagatesIt() throws SQLException {
        final Exception checkedFailure = new Exception("undeclared checked failure");
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        final BigInteger failingBigInt = new BigInteger("42") {
            @Override
            public long longValueExact() {
                JdbcFailures.rethrow(checkedFailure);
                return 0L;
            }
        };
        query.onClose(() -> {
            throw closeFailure;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> query.setLong(1, failingBigInt));

        assertSame(checkedFailure, thrown);
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
        verify(preparedStatement, never()).setLong(anyInt(), anyLong());
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    // Tests for setFloat with null wrapper
    @Test
    public void testSetFloat_Wrapper_Null() throws SQLException {
        TestQuery result = query.setFloat(1, (Float) null);
        assertSame(query, result);
        // Per JDBC spec, Java float maps to SQL REAL. (Types.FLOAT is the alias for Types.DOUBLE.)
        verify(preparedStatement).setNull(1, Types.REAL);
        verify(preparedStatement, never()).setNull(1, Types.FLOAT);
    }

    @Test
    public void testSetFloat_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setFloat(1, (Float) 1.5f);
        assertSame(query, result);
        verify(preparedStatement).setFloat(1, 1.5f);
    }

    // setFloat(int, Float, float) - non-null branch (line 867) was not covered
    @Test
    public void testSetFloat_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setFloat(1, Float.valueOf(2.5f), 0.0f);
        assertSame(query, result);
        verify(preparedStatement).setFloat(1, 2.5f);
    }

    // Tests for setDouble with null wrapper
    @Test
    public void testSetDouble_Wrapper_Null() throws SQLException {
        TestQuery result = query.setDouble(1, (Double) null);
        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.DOUBLE);
    }

    @Test
    public void testSetDouble_Wrapper_NonNull() throws SQLException {
        TestQuery result = query.setDouble(1, (Double) 3.14);
        assertSame(query, result);
        verify(preparedStatement).setDouble(1, 3.14);
    }

    // setDouble(int, Double, double) - non-null branch (line 965) was not covered
    @Test
    public void testSetDouble_WithDefault_NonNull() throws SQLException {
        TestQuery result = query.setDouble(1, Double.valueOf(1.23), 0.0);
        assertSame(query, result);
        verify(preparedStatement).setDouble(1, 1.23);
    }

    @Test
    public void testSetNString_NonNull() throws SQLException {
        TestQuery result = query.setNString(1, (CharSequence) "hello");
        assertSame(query, result);
        verify(preparedStatement).setNString(1, "hello");
    }

    @Test
    public void testSetNString_Null() throws SQLException {
        query.setNString(1, (CharSequence) null);
        verify(preparedStatement).setNString(1, null);
    }

    @Test
    public void testSetDate_SqlDate_WithCalendar() throws SQLException {
        java.sql.Date sqlDate = new java.sql.Date(2000L);
        Calendar cal = Calendar.getInstance();
        query.setDate(1, sqlDate, cal);
        verify(preparedStatement).setDate(1, sqlDate, cal);
    }

    // setDate(int, java.util.Date) with java.sql.Date instance when instanceof check is true (L1251)
    @Test
    public void testSetDate_UtilDate_WithSqlDateInstance() throws SQLException {
        final java.sql.Date sqlDate = new java.sql.Date(5000L);
        query.setDate(1, (java.util.Date) sqlDate);
        verify(preparedStatement).setDate(1, sqlDate);
    }

    // setDate(int, java.util.Date) - converts non-sql Date to java.sql.Date
    @Test
    public void testSetDate_UtilDate_NonNull() throws SQLException {
        java.util.Date utilDate = new java.util.Date(1000L);
        query.setDate(1, utilDate);
        verify(preparedStatement).setDate(1, new java.sql.Date(1000L));
    }

    @Test
    public void testSetDate_UtilDate_Null() throws SQLException {
        query.setDate(1, (java.util.Date) null);
        verify(preparedStatement).setDate(1, (java.sql.Date) null);
    }

    @Test
    public void testSetDate_LocalDate_NonNull() throws SQLException {
        LocalDate ld = LocalDate.of(2024, 1, 15);
        query.setDate(1, ld);
        verify(preparedStatement).setDate(1, java.sql.Date.valueOf(ld));
    }

    @Test
    public void testSetDate_LocalDate_Null() throws SQLException {
        query.setDate(1, (LocalDate) null);
        verify(preparedStatement).setDate(1, (java.sql.Date) null);
    }

    @Test
    void setDate_localDateOverflow_closesQueryAndSuppressesCloseFailure() throws SQLException {
        for (final LocalDate outOfRange : List.of(LocalDate.MAX, LocalDate.MIN)) {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            final IllegalArgumentException pqEx = assertThrows(IllegalArgumentException.class, () -> pq.setDate(1, outOfRange));
            assertTrue(pqEx.getMessage().contains("java.sql.Date"));
            assertSame(closeFailure, pqEx.getSuppressed()[0]);
            assertTrue(pq.isClosed);
            verify(ps).close();
            verify(ps, never()).setDate(anyInt(), any());
        }
    }

    @Test
    void extremeLocalDatesUseNativeObjectBindingForDirectRepeatedAndBatchParameters() throws SQLException {
        for (final LocalDate date : List.of(LocalDate.MIN, LocalDate.MAX)) {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObject(1, date);
                pq.setObjectForIndices(date, 2, 3);
                pq.addBatchParameters(List.of(date), LocalDate.class);
                pq.addBatchParameters(List.of(date));
            }
            verify(ps, times(3)).setObject(1, date);
            verify(ps).setObject(2, date);
            verify(ps).setObject(3, date);
            verify(ps, times(2)).addBatch();
            verify(ps, never()).setDate(anyInt(), any());
        }
    }

    @Test
    public void testSetTime_SqlTime_WithCalendar() throws SQLException {
        java.sql.Time sqlTime = new java.sql.Time(4000L);
        Calendar cal = Calendar.getInstance();
        query.setTime(1, sqlTime, cal);
        verify(preparedStatement).setTime(1, sqlTime, cal);
    }

    // setTime(int, java.util.Date) with java.sql.Time instance when instanceof check is true (L1333)
    @Test
    public void testSetTime_UtilDate_WithSqlTimeInstance() throws SQLException {
        final java.sql.Time sqlTime = new java.sql.Time(6000L);
        query.setTime(1, (java.util.Date) sqlTime);
        verify(preparedStatement).setTime(1, sqlTime);
    }

    // setTime(int, java.util.Date) - converts non-sql Time
    @Test
    public void testSetTime_UtilDate_NonNull() throws SQLException {
        java.util.Date utilDate = new java.util.Date(3000L);
        query.setTime(1, utilDate);
        verify(preparedStatement).setTime(1, new java.sql.Time(3000L));
    }

    @Test
    public void testSetTime_UtilDate_Null() throws SQLException {
        query.setTime(1, (java.util.Date) null);
        verify(preparedStatement).setTime(1, (java.sql.Time) null);
    }

    @Test
    public void testSetTime_LocalTime_NonNull() throws SQLException {
        LocalTime lt = LocalTime.of(14, 30, 0);
        query.setTime(1, lt);
        verify(preparedStatement).setTime(1, java.sql.Time.valueOf(lt));
    }

    @Test
    public void testSetTime_LocalTime_Null() throws SQLException {
        query.setTime(1, (LocalTime) null);
        verify(preparedStatement).setTime(1, (java.sql.Time) null);
    }

    @Test
    public void testSetTimestamp_SqlTimestamp_WithCalendar() throws SQLException {
        Timestamp ts = new Timestamp(6000L);
        Calendar cal = Calendar.getInstance();
        query.setTimestamp(1, ts, cal);
        verify(preparedStatement).setTimestamp(1, ts, cal);
    }

    // setTimestamp(int, java.util.Date) with java.sql.Timestamp instance when instanceof check is true (L1415)
    @Test
    public void testSetTimestamp_UtilDate_WithSqlTimestampInstance() throws SQLException {
        final java.sql.Timestamp sqlTs = new java.sql.Timestamp(7000L);
        query.setTimestamp(1, (java.util.Date) sqlTs);
        verify(preparedStatement).setTimestamp(1, sqlTs);
    }

    // setTimestamp variants
    @Test
    public void testSetTimestamp_UtilDate_NonNull() throws SQLException {
        java.util.Date utilDate = new java.util.Date(5000L);
        query.setTimestamp(1, utilDate);
        verify(preparedStatement).setTimestamp(1, new Timestamp(5000L));
    }

    @Test
    public void testSetTimestamp_UtilDate_Null() throws SQLException {
        query.setTimestamp(1, (java.util.Date) null);
        verify(preparedStatement).setTimestamp(1, (Timestamp) null);
    }

    @Test
    public void testSetTimestamp_LocalDateTime_NonNull() throws SQLException {
        LocalDateTime ldt = LocalDateTime.of(2024, 6, 15, 10, 30, 0);
        query.setTimestamp(1, ldt);
        verify(preparedStatement).setTimestamp(1, Timestamp.valueOf(ldt));
    }

    @Test
    public void testSetTimestamp_LocalDateTime_Null() throws SQLException {
        query.setTimestamp(1, (LocalDateTime) null);
        verify(preparedStatement).setTimestamp(1, (Timestamp) null);
    }

    @Test
    public void testSetTimestamp_ZonedDateTime_NonNull() throws SQLException {
        ZonedDateTime zdt = ZonedDateTime.now();
        query.setTimestamp(1, zdt);
        verify(preparedStatement).setTimestamp(1, Timestamp.from(zdt.toInstant()));
    }

    @Test
    public void testSetTimestamp_ZonedDateTime_Null() throws SQLException {
        query.setTimestamp(1, (ZonedDateTime) null);
        verify(preparedStatement).setTimestamp(1, (Timestamp) null);
    }

    @Test
    public void testSetTimestamp_OffsetDateTime_NonNull() throws SQLException {
        OffsetDateTime odt = OffsetDateTime.now();
        query.setTimestamp(1, odt);
        verify(preparedStatement).setTimestamp(1, Timestamp.from(odt.toInstant()));
    }

    @Test
    public void testSetTimestamp_OffsetDateTime_Null() throws SQLException {
        query.setTimestamp(1, (OffsetDateTime) null);
        verify(preparedStatement).setTimestamp(1, (Timestamp) null);
    }

    @Test
    public void testSetTimestamp_Instant_NonNull() throws SQLException {
        Instant instant = Instant.ofEpochMilli(7000L);
        query.setTimestamp(1, instant);
        verify(preparedStatement).setTimestamp(1, Timestamp.from(instant));
    }

    @Test
    public void testSetTimestamp_Instant_Null() throws SQLException {
        query.setTimestamp(1, (Instant) null);
        verify(preparedStatement).setTimestamp(1, (Timestamp) null);
    }

    @Test
    public void testSetObject_WithType_DelegatesToType() throws SQLException {
        final Type<String> strType = TypeFactory.getType(String.class);

        TestQuery result = query.setObject(1, "hello", strType);

        assertSame(query, result);
        verify(preparedStatement).setString(1, "hello");
    }

    // setObject(int, Object, int) validates sqlType against the standard java.sql.Types / JDBCType
    // constants (rejecting garbage up front with a clear IAE) and routes a null value through the spec'd
    // setNull path rather than setObject(i, null, sqlType).
    @Test
    public void testSetObject_IntSqlType_NonNull_PassesThrough() throws SQLException {
        query.setObject(1, "x", Types.VARCHAR);

        verify(preparedStatement).setObject(1, "x", Types.VARCHAR);
        verify(preparedStatement, never()).setNull(1, Types.VARCHAR);
    }

    @Test
    public void testSetObject_IntSqlType_Null_RoutesToSetNull() throws SQLException {
        query.setObject(1, null, Types.VARCHAR);

        verify(preparedStatement).setNull(1, Types.VARCHAR);
        verify(preparedStatement, never()).setObject(1, null, Types.VARCHAR);
    }

    @Test
    public void testSetObject_IntSqlType_Invalid_ThrowsIAE() {
        // 99999 is not a standard java.sql.Types / JDBCType constant.
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, "x", 99999));
    }

    @Test
    public void testSetObject_IntSqlType_Scale_Invalid_ThrowsIAE() {
        // The 4-arg int overload validates sqlType too.
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, "x", 99999, 2));
    }

    // Close-before-throw contract: an invalid sqlType closes the query (checkSqlType → closeSuppressingFailure),
    // so a later execution attempt fails with ISE instead of running on a half-configured statement.
    @Test
    @Tag("2025")
    public void testSetObject_IntSqlType_Invalid_ClosesQuery() {
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, "x", 99999));

        assertTrue(query.isClosed);
        assertThrows(IllegalStateException.class, () -> query.update());
    }

    @Test
    public void testSetObject_SQLType_Null_ThrowsIAE() {
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, "x", (SQLType) null));
    }

    @Test
    public void testSetParameters_IntArray() throws SQLException {
        TestQuery result = query.setParameters(new int[] { 1, 2, 3 });

        assertSame(query, result);
        verify(preparedStatement).setInt(1, 1);
        verify(preparedStatement).setInt(2, 2);
        verify(preparedStatement).setInt(3, 3);
    }

    // setParameters(ParametersSetter<Stmt>) — exception path closes the query (line 2791)
    @Test
    public void testSetParameters_ParametersSetter_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.setParameters((Jdbc.ParametersSetter<PreparedStatement>) stmt -> {
            throw new SQLException("setter failed");
        }));
    }

    @Test
    public void testSetParametersPreservesPrimaryFailureWhenCloseHandlerThrowsSameInstance() {
        final RuntimeException primaryFailure = new RuntimeException("setter and close failed");
        query.onClose(() -> {
            throw primaryFailure;
        });

        final RuntimeException thrown = assertThrows(RuntimeException.class, () -> query.setParameters((Jdbc.ParametersSetter<PreparedStatement>) stmt -> {
            throw primaryFailure;
        }));

        assertSame(primaryFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
    }

    // setParameters(T, BiParametersSetter<Stmt,T>) — exception path closes (line 2855)
    @Test
    public void testSetParameters_BiParametersSetter_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.setParameters("data", (Jdbc.BiParametersSetter<PreparedStatement, String>) (stmt, s) -> {
            throw new SQLException("bi-setter failed");
        }));
    }

    @Test
    public void testSetParametersFrom_Collection() throws SQLException {
        TestQuery result = query.setParametersFrom(2, List.of("a", "b"));

        assertSame(query, result);
        verify(preparedStatement).setString(2, "a");
        verify(preparedStatement).setString(3, "b");
    }

    // A null element takes the setObject(idx, null) branch (AbstractQuery L3021) rather than the
    // type-resolved path; non-null neighbours still use their resolved Type.
    @Test
    public void testSetParametersFrom_Collection_WithNullElement() throws SQLException {
        TestQuery result = query.setParametersFrom(1, Arrays.asList("a", null, "b"));

        assertSame(query, result);
        verify(preparedStatement).setString(1, "a");
        verify(preparedStatement).setObject(2, null);
        verify(preparedStatement).setString(3, "b");
    }

    @Test
    public void testSetParametersFromRejectsNonPositiveStartIndexForEmptyInput() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> query.setParametersFrom(0, new int[0]));

        assertTrue(thrown.getMessage().contains("startParameterIndex"));
        assertTrue(query.isClosed);
        verify(preparedStatement, never()).setInt(anyInt(), anyInt());
    }

    // settParameters(ParametersSetter<This>) — exception path closes (line 3117)
    @Test
    public void testSettParameters_ParametersSetter_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.settParameters((Jdbc.ParametersSetter<TestQuery>) q -> {
            throw new SQLException("settParameters failed");
        }));
    }

    // settParameters(T, BiParametersSetter<This,T>) — exception path closes (line 3165)
    @Test
    public void testSettParameters_BiParametersSetter_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.settParameters("params", (Jdbc.BiParametersSetter<TestQuery, String>) (q, s) -> {
            throw new SQLException("bi-settParameters failed");
        }));
    }

    // A setter, iterator or stream written in Kotlin (or using a sneaky throw) can throw a checked exception it does not
    // declare. It escaped the SQLException | RuntimeException | Error cleanup, leaving the statement (and a data-source
    // query's connection, released by a close handler) open. It must close the query and propagate unchanged.
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = { "setParameters", "setParametersWithArg", "settParameters", "settParametersWithArg",
            "setObjectForIndicesStream", "setObjectForIndicesReader", "addBatchParametersRows", "addBatchParametersTyped", "addBatchParametersBiSetter",
            "addBatchParametersTriSetter", "configureStatement", "configureStatementBi" })
    void userCodeThrowsUndeclaredCheckedException_closesQueryAndPropagatesIt(final String operation) throws SQLException {
        final Exception checkedFailure = new Exception("undeclared checked failure");
        final java.util.concurrent.atomic.AtomicInteger connectionReleases = new java.util.concurrent.atomic.AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        final Throwable thrown = assertThrows(Throwable.class, undeclaredCheckedFailureCall(operation, checkedFailure));

        assertSame(checkedFailure, thrown);
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
        assertEquals(1, connectionReleases.get());
    }

    // The same sites with a close handler that fails too: the undeclared checked exception stays primary and carries the
    // handler failure as suppressed (closeSuppressingFailure), instead of the handler failure replacing it.
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = { "setParameters", "setParametersWithArg", "settParameters", "settParametersWithArg",
            "setObjectForIndicesStream", "setObjectForIndicesReader", "addBatchParametersRows", "addBatchParametersTyped", "addBatchParametersBiSetter",
            "addBatchParametersTriSetter", "configureStatement", "configureStatementBi" })
    void userCodeThrowsUndeclaredCheckedException_closeHandlerFailureIsSuppressed(final String operation) throws SQLException {
        final Exception checkedFailure = new Exception("undeclared checked failure");
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        query.onClose(() -> {
            throw closeFailure;
        });

        final Throwable thrown = assertThrows(Throwable.class, undeclaredCheckedFailureCall(operation, checkedFailure));

        assertSame(checkedFailure, thrown);
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    private org.junit.jupiter.api.function.Executable undeclaredCheckedFailureCall(final String operation, final Exception checkedFailure) {
        final java.util.Iterator<String> failingRows = new java.util.Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public String next() {
                return throwUndeclaredChecked(checkedFailure);
            }
        };

        return switch (operation) {
            case "setParameters" -> () -> query.setParameters((Jdbc.ParametersSetter<PreparedStatement>) stmt -> throwUndeclaredChecked(checkedFailure));
            case "setParametersWithArg" -> () -> query.setParameters("x",
                    (Jdbc.BiParametersSetter<PreparedStatement, String>) (stmt, v) -> throwUndeclaredChecked(checkedFailure));
            case "settParameters" -> () -> query.settParameters((Jdbc.ParametersSetter<TestQuery>) q -> throwUndeclaredChecked(checkedFailure));
            case "settParametersWithArg" -> () -> query.settParameters("x",
                    (Jdbc.BiParametersSetter<TestQuery, String>) (q, v) -> throwUndeclaredChecked(checkedFailure));
            case "setObjectForIndicesStream" -> () -> query.setObjectForIndices(new java.io.InputStream() {
                @Override
                public int read() {
                    return throwUndeclaredChecked(checkedFailure);
                }
            }, 1, 2);
            case "setObjectForIndicesReader" -> () -> query.setObjectForIndices(new java.io.Reader() {
                @Override
                public int read(final char[] buffer, final int offset, final int length) {
                    return throwUndeclaredChecked(checkedFailure);
                }

                @Override
                public void close() {
                }
            }, 1, 2);
            case "addBatchParametersRows" -> () -> query.addBatchParameters(failingRows);
            case "addBatchParametersTyped" -> () -> query.addBatchParameters(failingRows, String.class);
            case "addBatchParametersBiSetter" -> () -> query.addBatchParameters(List.of("x").iterator(),
                    (Jdbc.BiParametersSetter<TestQuery, String>) (q, v) -> throwUndeclaredChecked(checkedFailure));
            case "addBatchParametersTriSetter" -> () -> query.addBatchParameters(List.of("x").iterator(),
                    (com.landawn.abacus.util.Throwables.TriConsumer<TestQuery, PreparedStatement, String, SQLException>) (q, stmt,
                            v) -> throwUndeclaredChecked(checkedFailure));
            case "configureStatement" -> () -> query.configureStatement(
                    (com.landawn.abacus.util.Throwables.Consumer<PreparedStatement, SQLException>) stmt -> throwUndeclaredChecked(checkedFailure));
            case "configureStatementBi" -> () -> query
                    .configureStatement((com.landawn.abacus.util.Throwables.BiConsumer<TestQuery, PreparedStatement, SQLException>) (q,
                            stmt) -> throwUndeclaredChecked(checkedFailure));
            default -> throw new IllegalArgumentException(operation);
        };
    }

    @SuppressWarnings("unchecked")
    private static <T, X extends Throwable> T throwUndeclaredChecked(final Throwable failure) throws X {
        throw (X) failure;
    }

    // BUG FIX: a custom (or Kotlin) Collection runs its own code in isEmpty()/iterator(), which the
    // addBatchParameters(Collection, ...) overloads called before the cleanup of the iterator overload they delegate to:
    // a failure there, also an undeclared checked one, left the query (and a data-source query's connection) open.
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = { "rows", "rowsIsEmpty", "typed", "biSetter", "triSetter" })
    void customBatchCollectionFailure_closesQueryAndPropagatesIt(final String operation) throws SQLException {
        final Exception checkedFailure = new Exception("undeclared checked failure");
        final java.util.concurrent.atomic.AtomicInteger connectionReleases = new java.util.concurrent.atomic.AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        final java.util.Collection<String> failingRows = new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<String> iterator() {
                return throwUndeclaredChecked(checkedFailure);
            }

            @Override
            public int size() {
                return "rowsIsEmpty".equals(operation) ? throwUndeclaredChecked(checkedFailure) : 1;
            }
        };

        final org.junit.jupiter.api.function.Executable call = switch (operation) {
            case "rows", "rowsIsEmpty" -> () -> query.addBatchParameters(failingRows);
            case "typed" -> () -> query.addBatchParameters(failingRows, String.class);
            case "biSetter" -> () -> query.addBatchParameters(failingRows, (Jdbc.BiParametersSetter<TestQuery, String>) (q, v) -> q.setString(1, v));
            case "triSetter" -> () -> query.addBatchParameters(failingRows,
                    (com.landawn.abacus.util.Throwables.TriConsumer<TestQuery, PreparedStatement, String, SQLException>) (q, stmt, v) -> q.setString(1, v));
            default -> throw new IllegalArgumentException(operation);
        };

        assertSame(checkedFailure, assertThrows(Throwable.class, call));
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
        assertEquals(1, connectionReleases.get());
    }

    @Test
    public void testSetNullForIndices() throws SQLException {
        TestQuery result = query.setNullForIndices(Types.INTEGER, 1, 3);

        assertSame(query, result);
        verify(preparedStatement).setNull(1, Types.INTEGER);
        verify(preparedStatement).setNull(3, Types.INTEGER);
    }

    @Test
    public void testAddBatchParameters_IteratorOfScalarValues() throws SQLException {
        TestQuery result = query.addBatchParameters(List.of(1, 2).iterator());

        assertSame(query, result);
        verify(preparedStatement).setInt(1, 1);
        verify(preparedStatement).setInt(1, 2);
        verify(preparedStatement, times(2)).addBatch();
    }

    // addBatchParameters(Iterator, BiParametersSetter) - lines 3867-3891
    @Test
    public void testAddBatchParameters_IteratorWithBiParametersSetter() throws SQLException {
        final List<String> items = List.of("a", "b");
        TestQuery result = query.addBatchParameters(items.iterator(), (Jdbc.BiParametersSetter<TestQuery, String>) (q, s) -> preparedStatement.setString(1, s));
        assertSame(query, result);
        verify(preparedStatement).setString(1, "a");
        verify(preparedStatement).setString(1, "b");
        verify(preparedStatement, times(2)).addBatch();
    }

    // addBatchParameters(Collection, BiParametersSetter) - lines 3838-3843
    @Test
    public void testAddBatchParameters_CollectionWithBiParametersSetter() throws SQLException {
        final List<Integer> items = List.of(10, 20);
        TestQuery result = query.addBatchParameters(items, (Jdbc.BiParametersSetter<TestQuery, Integer>) (q, v) -> preparedStatement.setInt(1, v));
        assertSame(query, result);
        verify(preparedStatement).setInt(1, 10);
        verify(preparedStatement).setInt(1, 20);
        verify(preparedStatement, times(2)).addBatch();
    }

    // ---- addBatchParameters(Iterator) must clear parameters before every row ----
    // Regression: AbstractQuery.addBatchParameters(Iterator) iterated setParameters(Collection)/setParameters(Object[])
    // without calling stmt.clearParameters() first — so when a follow-up row was shorter than the first, positions
    // beyond the new row's length retained values from the earlier row. AbstractQuery now clears before every row
    // (including the first, to also drop any positions pre-bound via setXxx), matching NamedQuery's pattern.

    @Test
    public void testAddBatchParameters_Iterator_Collection_ClearsBetweenRows() throws SQLException {
        final java.util.List<java.util.Collection<?>> rows = new java.util.ArrayList<>();
        rows.add(java.util.Arrays.asList("a", "b", "c"));
        rows.add(java.util.Arrays.asList("x", "y"));

        query.addBatchParameters(rows.iterator());

        // clearParameters() is called before every row (including the first) — twice for two rows.
        verify(preparedStatement, times(2)).clearParameters();
        // Both rows reached addBatch.
        verify(preparedStatement, times(2)).addBatch();
    }

    @Test
    public void testAddBatchParameters_Iterator_ObjectArray_ClearsBetweenRows() throws SQLException {
        final java.util.List<Object[]> rows = new java.util.ArrayList<>();
        rows.add(new Object[] { "a", "b", "c" });
        rows.add(new Object[] { "x", "y" });

        query.addBatchParameters(rows.iterator());

        verify(preparedStatement, times(2)).clearParameters();
        verify(preparedStatement, times(2)).addBatch();
    }

    // A null FIRST row fixes the single-value shape (documented): later collection rows are bound as one
    // value at position 1, parameters are never cleared, and no IllegalArgumentException is raised.
    @Test
    public void testAddBatchParameters_Iterator_NullFirstRow_FixesSingleValueShape() throws SQLException {
        final List<Object> rows = new ArrayList<>();
        rows.add(null);
        rows.add(List.of("a", "b"));

        assertSame(query, query.addBatchParameters(rows.iterator()));

        verify(preparedStatement).setObject(1, null);
        verify(preparedStatement, never()).setString(2, "b");
        verify(preparedStatement, never()).clearParameters();
        verify(preparedStatement, times(2)).addBatch();
        assertFalse(query.isClosed);
    }

    // An empty typed iterator adds no batch rows and leaves the query open and reusable.
    @Test
    @Tag("2025")
    public void testAddBatchParameters_TypedIterator_Empty_NoOp() throws SQLException {
        final TestQuery result = query.addBatchParameters(List.<String> of().iterator(), String.class);

        assertSame(query, result);
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).addBatch();
    }

    @Test
    public void testAddBatchParameters_EmptyCollection() throws SQLException {
        TestQuery result = query.addBatchParameters(List.of());

        assertSame(query, result);
        verify(preparedStatement, never()).addBatch();
    }

    // addBatchParameters(Collection<T>, Class<T>) with empty collection resolves element type eagerly and returns early
    @Test
    public void testAddBatchParameters_EmptyCollectionWithType() throws SQLException {
        TestQuery result = query.addBatchParameters(List.<String> of(), String.class);
        assertSame(query, result);
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).addBatch();
    }

    // addBatchParameters(Iterator) with empty iterator should return early (line 3679-3680)
    @Test
    public void testAddBatchParameters_EmptyIterator() throws SQLException {
        TestQuery result = query.addBatchParameters(List.of().iterator());
        assertSame(query, result);
        verify(preparedStatement, never()).addBatch();
    }

    // Mixed-shape batch rows: the first element fixes the row shape; a later element of a different
    // shape fails with ClassCastException and the query closes on the failure path.
    @Test
    @Tag("2025")
    public void testAddBatchParameters_Iterator_MixedShapes_ClosesQuery() {
        final List<Object> rows = new ArrayList<>();
        rows.add(List.of("a"));
        rows.add(new Object[] { "b" });

        assertThrows(ClassCastException.class, () -> query.addBatchParameters(rows.iterator()));
        assertTrue(query.isClosed);
    }

    // addBatchParameters(Iterator) exception closes query (L3717)
    @Test
    public void testAddBatchParameters_Iterator_ExceptionClosesQuery() throws SQLException {
        doThrow(new SQLException("addBatch failed")).when(preparedStatement).addBatch();
        assertThrows(SQLException.class, () -> query.addBatchParameters(Arrays.asList("x").iterator()));
        verify(preparedStatement).close();
    }

    // addBatchParameters(Iterator, Class) exception closes query (L3764)
    @Test
    public void testAddBatchParameters_IteratorWithClass_ExceptionClosesQuery() throws SQLException {
        doThrow(new SQLException("addBatch failed")).when(preparedStatement).addBatch();
        assertThrows(SQLException.class, () -> query.addBatchParameters(Arrays.asList("x").iterator(), String.class));
        verify(preparedStatement).close();
    }

    // addBatchParameters(Iterator, BiParametersSetter) exception closes query (L3887)
    @Test
    public void testAddBatchParameters_BiSetter_ExceptionClosesQuery() throws SQLException {
        assertThrows(RuntimeException.class, () -> query.addBatchParameters(Arrays.asList("x").iterator(), (q, val) -> {
            throw new RuntimeException("setter error");
        }));
        verify(preparedStatement).close();
    }

    // addBatchParameters(Iterator, TriParametersSetter) exception closes query (L4018)
    @Test
    public void testAddBatchParameters_TriSetter_ExceptionClosesQuery() throws SQLException {
        assertThrows(RuntimeException.class, () -> query.addBatchParameters(Arrays.asList("x").iterator(), (q, stmt2, val) -> {
            throw new RuntimeException("setter error");
        }));
        verify(preparedStatement).close();
    }

    // setFetchDirection: first call saves default (defaultFetchDirection < 0 branch)
    @Test
    public void testSetFetchDirection_FirstCall_SavesDefault() throws SQLException {
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_FORWARD);
        query.setFetchDirection(FetchDirection.FORWARD);
        verify(preparedStatement).getFetchDirection();
        verify(preparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
    }

    // setFetchDirection second call → default already saved, covers PC L4130 else branch
    @Test
    public void testSetFetchDirection_SecondCall_DoesNotResaveDefault() throws SQLException {
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_FORWARD);
        query.setFetchDirection(FetchDirection.FORWARD);
        query.setFetchDirection(FetchDirection.REVERSE);
        verify(preparedStatement, times(1)).getFetchDirection();
    }

    @Test
    public void testSetFetchSize() throws SQLException {
        TestQuery result = query.setFetchSize(-1);

        assertSame(query, result);
        verify(preparedStatement).setFetchSize(-1);
    }

    // setFetchSize second call → default already saved, covers PC L4180 else branch
    @Test
    public void testSetFetchSize_SecondCall_DoesNotResaveDefault() throws SQLException {
        when(preparedStatement.getFetchSize()).thenReturn(100);
        query.setFetchSize(50);
        query.setFetchSize(200);
        verify(preparedStatement, times(1)).getFetchSize();
    }

    // A failure while capturing the original value (before anything is changed) closes the query too.
    @Test
    public void testSetFetchSize_CaptureFailure_ClosesQuery() throws SQLException {
        final SQLException captureFailure = new SQLException("getFetchSize failed");
        when(preparedStatement.getFetchSize()).thenThrow(captureFailure);

        assertSame(captureFailure, assertThrows(SQLException.class, () -> query.setFetchSize(100)));

        verify(preparedStatement, never()).setFetchSize(anyInt());
        verify(preparedStatement).close();
    }

    // setMaxFieldSize second call → default already saved, covers PC L4208 else branch
    @Test
    public void testSetMaxFieldSize_SecondCall_DoesNotResaveDefault() throws SQLException {
        when(preparedStatement.getMaxFieldSize()).thenReturn(1024);
        query.setMaxFieldSize(512);
        query.setMaxFieldSize(2048);
        verify(preparedStatement, times(1)).getMaxFieldSize();
    }

    // setMaxRows second call should reuse the captured default (covers the
    // `if (defaultMaxRows < 0)` else branch).
    @Test
    public void testSetMaxRows_SecondCallDoesNotRecaptureDefault() throws SQLException {
        when(preparedStatement.getMaxRows()).thenReturn(50);

        query.setMaxRows(200);
        query.setMaxRows(300);

        // getMaxRows captured exactly once
        verify(preparedStatement, times(1)).getMaxRows();
        verify(preparedStatement).setMaxRows(200);
        verify(preparedStatement).setMaxRows(300);

        query.close();

        verify(preparedStatement).setMaxRows(50); // still restored to original
    }

    @Test
    public void testSetLargeMaxRows_SecondCallDoesNotRecaptureDefault() throws SQLException {
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);

        query.setLargeMaxRows(500L);
        query.setLargeMaxRows(600L);

        verify(preparedStatement, times(1)).getLargeMaxRows();
        verify(preparedStatement).setLargeMaxRows(500L);
        verify(preparedStatement).setLargeMaxRows(600L);

        query.close();

        verify(preparedStatement).setLargeMaxRows(75L);
    }

    // Regression: a driver without setLargeMaxRows support (JDBC 4.2 default throws UnsupportedOperationException)
    // used to leave the captured default behind, so closing the query replayed setLargeMaxRows and hit the UOE again.
    @Test
    public void testSetLargeMaxRows_UnsupportedByDriver_DoesNotReplayOnClose() throws SQLException {
        final UnsupportedOperationException unsupported = new UnsupportedOperationException("setLargeMaxRows not implemented");
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);
        doThrow(unsupported).when(preparedStatement).setLargeMaxRows(anyLong());

        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class, () -> query.setLargeMaxRows(500L));

        assertSame(unsupported, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        verify(preparedStatement, times(1)).setLargeMaxRows(anyLong()); // only the user's failed call; no replay on close
        verify(preparedStatement).close();
        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // setQueryTimeout second call → default already saved, covers PC L4281 else branch
    @Test
    public void testSetQueryTimeout_SecondCall_DoesNotResaveDefault() throws SQLException {
        when(preparedStatement.getQueryTimeout()).thenReturn(30);
        query.setQueryTimeout(10);
        query.setQueryTimeout(60);
        verify(preparedStatement, times(1)).getQueryTimeout();
    }

    // -------------------------------------------------------------------------
    // Untyped holders, char/temporal conversions, overflow & batch shape rules
    // -------------------------------------------------------------------------

    public static class SampleBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    static final class EncodedTestInput extends ByteArrayInputStream {
        EncodedTestInput(final byte[] data) {
            super(data);
        }
    }

    private static final class EncodedTestInputType extends AbstractType<EncodedTestInput> {
        static final AtomicInteger SET_CALLS = new AtomicInteger();

        EncodedTestInputType() {
            super(EncodedTestInput.class.getName());
        }

        @Override
        public Class<EncodedTestInput> javaType() {
            return EncodedTestInput.class;
        }

        @Override
        public EncodedTestInput valueOf(final String str) {
            return str == null ? null : new EncodedTestInput(str.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String stringOf(final EncodedTestInput x) {
            return x == null ? null : "encoded";
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final EncodedTestInput parameter) throws SQLException {
            SET_CALLS.incrementAndGet();
            stmt.setString(columnIndex, "custom-encoded");
        }
    }

    static {
        TypeFactory.registerType(EncodedTestInput.class.getCanonicalName(), new EncodedTestInputType());
    }

    @Test
    void untypedHoldersPreserveRuntimeTypesOverflowChecksCustomStreamAndNestedUnwrapping() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Instant now = Instant.parse("2026-05-01T12:00:00Z");
        final SampleBean bean = new SampleBean();
        bean.setName("alice");

        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.setObject(1, Optional.of(now));
            verify(stmt).setTimestamp(1, Timestamp.from(now));

            assertThrows(IllegalArgumentException.class, () -> pq.setObject(1, Optional.of(Instant.MAX)));
            assertFalse(pq.isClosed);

            pq.setObject(2, Optional.of(bean));
            final ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
            verify(stmt).setString(eq(2), json.capture());
            assertTrue(json.getValue().contains("alice"));

            pq.setObject(3, Optional.empty());
            verify(stmt).setObject(3, null);

            EncodedTestInputType.SET_CALLS.set(0);
            pq.setObject(4, Optional.of(new EncodedTestInput(new byte[] { 1, 2 })));
            pq.setObjectForIndices(Optional.of(new EncodedTestInput(new byte[] { 3, 4 })), 5, 6);
            assertEquals(3, EncodedTestInputType.SET_CALLS.get());
            verify(stmt).setString(4, "custom-encoded");
            verify(stmt).setString(5, "custom-encoded");
            verify(stmt).setString(6, "custom-encoded");

            final byte[] payload = { 10, 20, 30 };
            pq.setObjectForIndices(Holder.of(Optional.of(new ByteArrayInputStream(payload))), 7, 8);
            final ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt).setBinaryStream(eq(7), streamCaptor.capture());
            verify(stmt).setBinaryStream(eq(8), streamCaptor.capture());
            for (final InputStream is : streamCaptor.getAllValues()) {
                assertArrayEquals(payload, is.readAllBytes());
            }

            final Holder<Object> cyclic = new Holder<>();
            cyclic.setValue(cyclic);
            assertThrows(IllegalArgumentException.class, () -> pq.setObject(9, cyclic));
            assertThrows(IllegalArgumentException.class, () -> pq.setObjectForIndices(cyclic, 9, 10));

            pq.addBatchParameters(List.<Object> of(Optional.of(now), Holder.of(Optional.of(bean))).iterator());
            verify(stmt, times(2)).setTimestamp(1, Timestamp.from(now));
            verify(stmt, times(2)).addBatch();
        }
    }

    @Test
    void mutableNestedHolderIsObservedOnceWithUnwrappedValue() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Blob blob = mock(Blob.class);
        final List<Object> observed = new ArrayList<>();
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.bindingObserver = observed::add;
            pq.setObject(1, Holder.of(Holder.of(blob)));
        }
        assertEquals(1, observed.size());
        assertSame(blob, observed.get(0));
        verify(stmt).setBlob(1, blob);
    }

    @Test
    void addBatchParametersFetchesAndCastsBeforeClearParameters() throws SQLException {
        final PreparedStatement stmt1 = mock(PreparedStatement.class);
        final PreparedQuery q1 = new PreparedQuery(stmt1);
        assertThrows(ClassCastException.class, () -> q1.addBatchParameters(List.<Object> of(List.of("a"), "wrong-shape").iterator()));
        verify(stmt1, times(1)).clearParameters();
        verify(stmt1).close();

        final PreparedStatement stmt2 = mock(PreparedStatement.class);
        final PreparedQuery q2 = new PreparedQuery(stmt2);
        assertThrows(ClassCastException.class, () -> q2.addBatchParameters(List.<Object> of(new Object[] { "a" }, "wrong-shape").iterator()));
        verify(stmt2, times(1)).clearParameters();
        verify(stmt2).close();
    }

    @Test
    public void testSetStringCharAndCharacter() throws SQLException {
        query.setString(1, 'Z').setString(2, Character.valueOf('A')).setString(3, (Character) null);

        verify(preparedStatement).setString(1, "Z");
        verify(preparedStatement).setString(2, "A");
        verify(preparedStatement).setString(3, null);
    }

    @Test
    public void testSetParametersFromRejectsIndexOverflowAcrossAllOverloads() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new int[] { 1, 2 }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new long[] { 1L, 2L }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new String[] { "a", "b" }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new Integer[] { 1, 2 }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, List.of("a", "b")));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, List.of("a", "b"), String.class));

        query.setParametersFrom(Integer.MAX_VALUE, new int[0]);
        query.setParametersFrom(Integer.MAX_VALUE, new int[] { 42 });
        verify(preparedStatement).setInt(Integer.MAX_VALUE, 42);
    }

    @Test
    public void testSetParametersFromOverflowMessagesAndQueryClosed() {
        final TestQuery arrayQuery = new TestQuery(mock(PreparedStatement.class));
        final IllegalArgumentException arrayOverflow = assertThrows(IllegalArgumentException.class,
                () -> arrayQuery.setParametersFrom(Integer.MAX_VALUE, new int[] { 1, 2 }));
        assertTrue(arrayOverflow.getMessage().contains("'startParameterIndex' + parameters.length overflows int"), arrayOverflow.getMessage());
        assertTrue(arrayQuery.isClosed);

        final TestQuery collectionQuery = new TestQuery(mock(PreparedStatement.class));
        final IllegalArgumentException collectionOverflow = assertThrows(IllegalArgumentException.class,
                () -> collectionQuery.setParametersFrom(Integer.MAX_VALUE, List.of("a", "b"), String.class));
        assertTrue(collectionOverflow.getMessage().contains("'startParameterIndex' + parameters.size() overflows int"), collectionOverflow.getMessage());
        assertTrue(collectionQuery.isClosed);
    }

    @Test
    public void testSetTemporalForIndicesConvertsUtilDateOnce() throws SQLException {
        final AtomicInteger getTimeCalls = new AtomicInteger();
        final Date customDate = new Date(1_700_000_000_000L) {
            @Override
            public long getTime() {
                getTimeCalls.incrementAndGet();
                return super.getTime();
            }
        };

        query.setDateForIndices(customDate, 1, 2, 3);
        assertEquals(1, getTimeCalls.get());
        final ArgumentCaptor<java.sql.Date> dateCaptor = ArgumentCaptor.forClass(java.sql.Date.class);
        verify(preparedStatement, times(3)).setDate(anyInt(), dateCaptor.capture());
        assertSame(dateCaptor.getAllValues().get(0), dateCaptor.getAllValues().get(1));
        assertSame(dateCaptor.getAllValues().get(1), dateCaptor.getAllValues().get(2));

        getTimeCalls.set(0);
        query.setTimeForIndices(customDate, 4, 5);
        assertEquals(1, getTimeCalls.get());

        getTimeCalls.set(0);
        query.setTimestampForIndices(customDate, 6, 7);
        assertEquals(1, getTimeCalls.get());

        query.setDateForIndices((Date) null, 8);
        verify(preparedStatement).setDate(8, null);
    }

    @Test
    public void testBatchParametersSkipsIteratorOnEmptyAndClosesOnNullIteratorOrSingleValueBatch() throws SQLException {
        final CollectionWithTrackingIterator emptyTracking = new CollectionWithTrackingIterator(0, false);
        query.addBatchParameters(emptyTracking, (q, v) -> q.setString(1, v));
        query.addBatchParameters(emptyTracking, (q, s, v) -> s.setString(1, v));
        assertEquals(0, emptyTracking.iteratorCalls.get());

        final PreparedStatement brokenStmt = mock(PreparedStatement.class);
        final TestQuery brokenQuery = new TestQuery(brokenStmt);
        final CollectionWithTrackingIterator nullIterColl = new CollectionWithTrackingIterator(1, true);
        assertThrows(IllegalArgumentException.class, () -> brokenQuery.addBatchParameters(nullIterColl, (q, v) -> q.setString(1, v)));
        assertTrue(brokenQuery.isClosed);
        verify(brokenStmt).close();

        query.addBatchParameters(Arrays.asList("alpha", null, "beta").iterator());
        verify(preparedStatement).setString(1, "alpha");
        verify(preparedStatement).setObject(1, null);
        verify(preparedStatement).setString(1, "beta");
        verify(preparedStatement, times(3)).addBatch();
    }

    @Test
    public void testSingleValueBatchParametersBindEachRowByItsOwnRuntimeType() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final TestQuery q = new TestQuery(stmt);

        q.addBatchParameters(Arrays.<Object> asList(1, "a", 2L, null, "b", 3, 4).iterator());

        final InOrder order = inOrder(stmt);
        order.verify(stmt).setInt(1, 1);
        order.verify(stmt).addBatch();
        order.verify(stmt).setString(1, "a");
        order.verify(stmt).addBatch();
        order.verify(stmt).setLong(1, 2L);
        order.verify(stmt).addBatch();
        order.verify(stmt).setObject(1, null);
        order.verify(stmt).addBatch();
        order.verify(stmt).setString(1, "b");
        order.verify(stmt).addBatch();
        order.verify(stmt).setInt(1, 3);
        order.verify(stmt).addBatch();
        order.verify(stmt).setInt(1, 4);
        order.verify(stmt).addBatch();
        verify(stmt, never()).setObject(anyInt(), any(Integer.class));
        verify(stmt, never()).setObject(anyInt(), any(Long.class));
        verify(stmt, never()).setObject(anyInt(), any(String.class));
        assertFalse(q.isClosed);
        verify(stmt, never()).clearParameters();
    }

    @Test
    public void testAddBatchParametersCollectionOverloadsRejectNullIteratorAndClose() throws SQLException {
        for (int overload = 0; overload < 4; overload++) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TestQuery q = new TestQuery(stmt);
            final CollectionWithTrackingIterator nullIterColl = new CollectionWithTrackingIterator(1, true);
            final int o = overload;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                switch (o) {
                    case 0 -> q.addBatchParameters(nullIterColl);
                    case 1 -> q.addBatchParameters(nullIterColl, String.class);
                    case 2 -> q.addBatchParameters(nullIterColl, (qq, v) -> qq.setString(1, v));
                    default -> q.addBatchParameters(nullIterColl, (qq, s, v) -> s.setString(1, v));
                }
            });

            assertEquals("'batchParameters.iterator()' can't be null", thrown.getMessage(), "overload " + overload);
            assertTrue(q.isClosed, "overload " + overload);
            verify(stmt).close();
            verify(stmt, never()).addBatch();
        }
    }

    private static final class CollectionWithTrackingIterator extends AbstractCollection<String> {
        final int size;
        final boolean returnNullIterator;
        final AtomicInteger iteratorCalls = new AtomicInteger();

        CollectionWithTrackingIterator(final int size, final boolean returnNullIterator) {
            this.size = size;
            this.returnNullIterator = returnNullIterator;
        }

        @Override
        public Iterator<String> iterator() {
            iteratorCalls.incrementAndGet();
            return returnNullIterator ? null : Collections.emptyIterator();
        }

        @Override
        public int size() {
            return size;
        }
    }

    public static final class UnresolvableParameterValue {
    }

    @Test
    void parameterElementTypeResolutionFailureClosesTheQuery() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final IOException undeclaredFailure = new IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int overload = 0; overload < 4; overload++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + overload);
                doThrow(closeFailure).when(stmt).close();
                final AtomicInteger handlerRuns = new AtomicInteger();
                final TestQuery q = new TestQuery(stmt).closeAfterExecution(false).onClose(handlerRuns::incrementAndGet);
                final int o = overload;
                final List<UnresolvableParameterValue> values = List.of(new UnresolvableParameterValue());

                try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                    types.when(() -> Type.of(UnresolvableParameterValue.class)).thenAnswer(inv -> {
                        throw failure;
                    });

                    final Throwable thrown = assertThrows(Throwable.class, () -> {
                        switch (o) {
                            case 0 -> q.setParameters(values, UnresolvableParameterValue.class);
                            case 1 -> q.setParametersFrom(2, values, UnresolvableParameterValue.class);
                            case 2 -> q.setParameters(List.<UnresolvableParameterValue> of(), UnresolvableParameterValue.class);
                            default -> q.setParametersFrom(2, List.<UnresolvableParameterValue> of(), UnresolvableParameterValue.class);
                        }
                    });

                    assertSame(failure, thrown, "overload " + o);
                }

                assertTrue(q.isClosed, "overload " + overload);
                assertEquals(1, handlerRuns.get(), "overload " + overload);
                verify(stmt).close();
                verify(stmt, never()).setObject(anyInt(), any());
                verify(stmt, never()).setString(anyInt(), anyString());
                assertTrue(Arrays.asList(failure.getSuppressed()).contains(closeFailure), "overload " + overload);
            }
        }
    }

    @Test
    void resolvableElementTypeStillBindsThroughThatType() throws SQLException {
        query.setParameters(Arrays.asList("a", null), String.class);
        query.setParametersFrom(3, List.of(5), Integer.class);

        verify(preparedStatement).setString(1, "a");
        verify(preparedStatement).setString(2, null);
        verify(preparedStatement).setInt(3, 5);
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedPartialBindingPreservesCallerOwnershipAndDriverFailure(final boolean typed) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException bindingFailure = new SQLException("binding");
        doThrow(bindingFailure).when(stmt).setString(3, "second");
        final PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false);

        final List<String> values = List.of("first", "second");
        final SQLException thrown = assertThrows(SQLException.class, () -> {
            if (typed) {
                pq.setParametersFrom(2, values, String.class);
            } else {
                pq.setParametersFrom(2, values);
            }
        });

        assertSame(bindingFailure, thrown);
        verify(stmt).setString(2, "first");
        assertFalse(pq.isClosed);
        pq.close();
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void collectionFailureBeforeBindingLeavesStatementWithCaller(final boolean failInSize) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery pq = new PreparedQuery(stmt);
        final IllegalStateException failure = new IllegalStateException("collection");
        final AbstractCollection<String> values = new AbstractCollection<>() {
            @Override
            public int size() {
                if (failInSize) {
                    throw failure;
                }
                return 1;
            }

            @Override
            public Iterator<String> iterator() {
                throw failure;
            }
        };

        assertSame(failure, assertThrows(IllegalStateException.class, () -> pq.setParameters(values)));
        verify(stmt, never()).close();
        pq.close();
        verify(stmt).close();
    }

    @Test
    void growingCollectionDoesNotBindAWrappedPosition() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery pq = new PreparedQuery(stmt);
        final AbstractCollection<String> growing = new AbstractCollection<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Iterator<String> iterator() {
                return List.of("last", "extra").iterator();
            }
        };

        assertThrows(IllegalArgumentException.class, () -> pq.setParametersFrom(Integer.MAX_VALUE, growing));
        verify(stmt).setString(Integer.MAX_VALUE, "last");
        verify(stmt, never()).setString(Integer.MIN_VALUE, "extra");
        verify(stmt).close();
    }

    // -------------------------------------------------------------------------
    // Timestamp overflow cleanup split
    // -------------------------------------------------------------------------

    private static final Instant TIMESTAMP_TOO_LATE = Instant.ofEpochSecond(Long.MAX_VALUE / 1000 + 1);

    @Test
    void directSetTimestampOverflowClosesTheQuery() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setTimestamp(1, TIMESTAMP_TOO_LATE));

        assertTrue(query.isClosed);
        verify(preparedStatement, never()).setTimestamp(anyInt(), any(Timestamp.class));
    }

    @Test
    void setObjectTimestampOverflowLeavesTheQueryOpen() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, TIMESTAMP_TOO_LATE));
        assertFalse(query.isClosed);

        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, TIMESTAMP_TOO_LATE, Type.of(Instant.class)));
        assertFalse(query.isClosed);
    }

    @Test
    void positionalSetParametersTimestampOverflowLeavesTheQueryOpen() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setParameters("a", 1, TIMESTAMP_TOO_LATE));
        assertFalse(query.isClosed);

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(new Instant[] { TIMESTAMP_TOO_LATE }));
        assertFalse(query.isClosed);
    }

    // -------------------------------------------------------------------------
    // Repeated stream & single-value batch binding
    // -------------------------------------------------------------------------

    @Tag("integration")
    @Test
    void repeatedByteStreamIndicesBindCompleteValuesWithAnEagerDriver() throws Exception {
        final byte[] expected = { 1, 2, 3 };
        final TrackingInputStream input = new TrackingInputStream(expected);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:indices_bytes");
             PreparedQuery pq = JdbcUtil.prepareQuery(connection, "select ?, ?")) {
            pq.setObjectForIndices(input, 2, 1, 2);
            pq.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                assertArrayEquals(expected, result.getBytes(1));
                assertArrayEquals(expected, result.getBytes(2));
                return null;
            });
        }
        assertFalse(input.closed, "The caller owns the stream");
    }

    @Tag("integration")
    @Test
    void repeatedReaderIndicesBindCompleteValuesWithAnEagerDriver() throws Exception {
        final TrackingReader reader = new TrackingReader("a\u03b2c");
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:indices_characters");
             PreparedQuery pq = JdbcUtil.prepareQuery(connection, "select ?, ?")) {
            pq.setObjectForIndices(reader, 2, 1, 2);
            pq.query((Jdbc.ResultExtractor<Void>) result -> {
                assertTrue(result.next());
                assertEquals("a\u03b2c", result.getString(1));
                assertEquals("a\u03b2c", result.getString(2));
                return null;
            });
        }
        assertFalse(reader.closed, "The caller owns the reader");
    }

    @Test
    void repeatedIndicesReceiveIndependentCursorsForDeferredDriverReads() throws Exception {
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
        try (PreparedQuery pq = new PreparedQuery(statement)) {
            pq.setObjectForIndices(new ByteArrayInputStream(new byte[] { 1, 2, 3 }), 1, 2);
            pq.setObjectForIndices(new StringReader("a\u03b2c"), 3, 4);
            assertEquals(2, byteBindings.size());
            assertEquals(2, characterBindings.size());
            for (final InputStream binding : byteBindings) {
                assertArrayEquals(new byte[] { 1, 2, 3 }, binding.readAllBytes());
            }
            for (final Reader binding : characterBindings) {
                assertEquals("a\u03b2c", readAllChars(binding));
            }
        }
    }

    @Test
    void singleIndexKeepsTheOriginalStreamsLazy() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2, 3 });
        final TrackingReader reader = new TrackingReader("abc");
        try (PreparedQuery pq = new PreparedQuery(statement)) {
            pq.setObjectForIndices(input, 1);
            pq.setObjectForIndices(reader, 2);
            verify(statement).setBinaryStream(1, input);
            verify(statement).setCharacterStream(2, reader);
            assertEquals(3, input.available());
            assertEquals('a', reader.read());
        }
        assertFalse(input.closed);
        assertFalse(reader.closed);
    }

    @Test
    void setObjectForIndices_holderWrappedStreamsAndSingleIndexLazyUnwrap() throws Exception {
        // 1) Optional<InputStream> across multiple indices
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Optional.of(new ByteArrayInputStream("for-indices".getBytes(StandardCharsets.UTF_8))), 1, 3);
            }

            assertEquals(List.of("for-indices", "for-indices"), captured);
        }

        // 2) Holder<Reader> across multiple indices
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Holder.of(new StringReader("holder-reader-data")), 1, 3);
            }
            assertEquals(Map.of(1, "holder-reader-data", 3, "holder-reader-data"), captured);
        }

        // 3) u.Optional<Reader> across multiple indices
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(u.Optional.of(new StringReader("u-opt-reader-data")), 2, 4);
            }
            assertEquals(Map.of(2, "u-opt-reader-data", 4, "u-opt-reader-data"), captured);
        }

        // 4) Single-index Optional<InputStream> unwraps and passes original stream directly without buffering
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final AtomicReference<InputStream> boundRef = new AtomicReference<>();
            doAnswer(inv -> {
                boundRef.set(inv.getArgument(1, InputStream.class));
                return null;
            }).when(ps).setBinaryStream(eq(1), any(InputStream.class));

            final InputStream singleStream = new ByteArrayInputStream("single-opt".getBytes(StandardCharsets.UTF_8));
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Optional.of(singleStream), 1);
            }
            assertSame(singleStream, boundRef.get());
        }
    }

    @Test
    void allIndicesAreValidatedBeforeConsumingCallerData() throws Exception {
        for (final int[] indices : new int[][] { null, {}, { 1, 0 }, { 1, -1 } }) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2, 3 });
            final PreparedQuery pq = new PreparedQuery(statement);
            assertThrows(IllegalArgumentException.class, () -> pq.setObjectForIndices(input, indices));
            assertEquals(3, input.available());
            assertFalse(input.closed);
            verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class));
            verify(statement).close();
        }
    }

    @Test
    void closedQueryDoesNotConsumeRepeatedStreams() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final TrackingInputStream input = new TrackingInputStream(new byte[] { 1, 2, 3 });
        final TrackingReader reader = new TrackingReader("abc");
        final PreparedQuery pq = new PreparedQuery(statement);
        pq.close();
        assertThrows(IllegalStateException.class, () -> pq.setObjectForIndices(input, 1, 2));
        assertThrows(IllegalStateException.class, () -> pq.setObjectForIndices(reader, 1, 2));
        assertEquals(3, input.available());
        assertEquals('a', reader.read());
        verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(statement, never()).setCharacterStream(anyInt(), any(Reader.class));
    }

    @Test
    void bufferingFailureClosesQueryWithoutBindingPartialValues() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final IOException readFailure = new IOException("stream failed");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw readFailure;
            }
        };
        final PreparedQuery pq = new PreparedQuery(statement);
        final SQLException thrown = assertThrows(SQLException.class, () -> pq.setObjectForIndices(input, 1, 2));
        assertSame(readFailure, thrown.getCause());
        verify(statement, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(statement).close();
    }

    @Test
    void readerFailurePreservesItsCauseWhenCleanupAlsoFails() throws Exception {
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
        final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
            throw closeFailure;
        });
        final SQLException thrown = assertThrows(SQLException.class, () -> pq.setObjectForIndices(reader, 1, 2));
        assertSame(readFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
        verify(statement, never()).setCharacterStream(anyInt(), any(Reader.class));
        verify(statement).close();
    }

    @Test
    void customStreamTypeKeepsItsOwnBindingSemantics() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        try (EncodedInput input = new EncodedInput();
             PreparedQuery pq = new PreparedQuery(statement)) {
            pq.setObjectForIndices(input, 1, 2);
            verify(statement).setString(1, "converted");
            verify(statement).setString(2, "converted");
            assertEquals(2, input.bindings);
            assertEquals(1, input.read());
        }
    }

    @Tag("integration")
    @Test
    void singleValueBatch_mixedNullsAndTypesEachBecomeOneRowAndKeepTheOtherPositions() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:single_value_batch");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t(seq INT AUTO_INCREMENT PRIMARY KEY, v VARCHAR(20), tag VARCHAR(20))");

            final List<Object> rows = Arrays.asList(null, "a", null, "b", 5, 'c');
            final int[] counts = JdbcUtil.prepareQuery(conn, "INSERT INTO t(v, tag) VALUES (?, ?)")
                    .setString(2, "kept")
                    .addBatchParameters(rows.iterator())
                    .batchUpdate();

            assertArrayEquals(new int[] { 1, 1, 1, 1, 1, 1 }, counts);
            assertEquals(Arrays.asList(null, "a", null, "b", "5", "c"),
                    JdbcUtil.prepareQuery(conn, "SELECT v FROM t WHERE tag = 'kept' ORDER BY seq").list(rs -> rs.getString(1)));
        }
    }

    @Tag("integration")
    @Test
    void singleValueBatch_singleElementAddsExactlyOneRow() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:single_value_batch_one");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t(v VARCHAR(20))");

            JdbcUtil.prepareQuery(conn, "INSERT INTO t(v) VALUES (?)").addBatchParameters(List.of("only").iterator()).batchUpdate();

            assertEquals(List.of("only"), JdbcUtil.prepareQuery(conn, "SELECT v FROM t").list(String.class));
        }
    }

    private static String readAllChars(final Reader reader) throws IOException {
        final StringBuilder result = new StringBuilder();
        for (int ch; (ch = reader.read()) != -1;) {
            result.append((char) ch);
        }
        return result.toString();
    }

    private static class TrackingInputStream extends ByteArrayInputStream {
        private boolean closed;

        TrackingInputStream(final byte[] bytes) {
            super(bytes);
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

    // -------------------------------------------------------------------------
    // Transaction-rejected binding integration tests
    // -------------------------------------------------------------------------

    public static class StreamInputs {
        private InputStream a;
        private InputStream b;

        public InputStream getA() {
            return a;
        }

        public void setA(final InputStream a) {
            this.a = a;
        }

        public InputStream getB() {
            return b;
        }

        public void setB(final InputStream b) {
            this.b = b;
        }
    }

    public static class StreamRow extends StreamInputs {
        private int n;

        public int getN() {
            return n;
        }

        public void setN(final int n) {
            this.n = n;
        }
    }

    @Nested
    @Tag("integration")
    class RejectedBinding {
        private JdbcDataSource ds;

        @BeforeEach
        void setUpDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:rejected_binding_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (var conn = ds.getConnection();
                 var stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE t (id INT PRIMARY KEY, n INT, a VARBINARY(10), b VARBINARY(10))");
                stmt.execute("INSERT INTO t (id) VALUES (1)");
            }
        }

        @AfterEach
        void dropDatabase() throws SQLException {
            try (var conn = ds.getConnection();
                 var stmt = conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            }
        }

        record Call(String name, String sql, Throwables.BiConsumer<AbstractQuery<?, ?>, InputStream, SQLException> binding) {
            @Override
            public String toString() {
                return name;
            }
        }

        private static Call positional(final String name, final Throwables.BiConsumer<PreparedQuery, InputStream, SQLException> binding) {
            return new Call("PreparedQuery." + name, "UPDATE t SET a = ?, b = ?", (q, input) -> binding.accept((PreparedQuery) q, input));
        }

        private static Call named(final String name, final Throwables.BiConsumer<NamedQuery, InputStream, SQLException> binding) {
            return new Call("NamedQuery." + name, "UPDATE t SET a = :a, b = :b", (q, input) -> binding.accept((NamedQuery) q, input));
        }

        private static Call callable(final String name, final Throwables.BiConsumer<CallableQuery, InputStream, SQLException> binding) {
            return new Call("CallableQuery." + name, "{call CONCAT(?, ?)}", (q, input) -> binding.accept((CallableQuery) q, input));
        }

        private static StreamInputs inputs(final InputStream input) {
            final StreamInputs inputs = new StreamInputs();
            inputs.setA(input);
            inputs.setB(input);
            return inputs;
        }

        static List<Call> calls() {
            final List<Call> calls = new ArrayList<>();
            calls.add(positional("setParameters(Object[])", (q, in) -> q.setParameters(new Object[] { in, in })));
            calls.add(positional("setParameters(List)", (q, in) -> q.setParameters(List.of(in, in))));
            calls.add(positional("setParametersFrom", (q, in) -> q.setParametersFrom(1, new Object[] { in, in })));
            calls.add(positional("setObjectForIndices", (q, in) -> q.setObjectForIndices(in, 1, 2)));
            calls.add(positional("addBatchParameters(List)", (q, in) -> q.addBatchParameters(List.<Object> of(new Object[] { in, in }))));
            calls.add(positional("setParameters(setter)", (q, in) -> q.setParameters(stmt -> q.setParameters(new Object[] { in, in }))));
            calls.add(positional("setParameters(x, setter)", (q, in) -> q.setParameters(in, (stmt, x) -> q.setParameters(new Object[] { x, x }))));
            calls.add(positional("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setParameters(new Object[] { in, in }))));
            calls.add(positional("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(new Object[] { x, x }))));
            calls.add(positional("settParameters(setter wrapping the rejection)", (q, in) -> q.settParameters(it -> {
                try {
                    it.setParameters(new Object[] { in, in });
                } catch (final IllegalStateException e) {
                    throw new IllegalStateException("wrapped: " + e.getMessage(), e);
                }
            })));

            calls.add(named("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", in, "b", in))));
            calls.add(named("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("a", in, "b", in))));
            calls.add(named("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("a", in, "b", in))));
            calls.add(named("setParameters((Object) EntityId)", (q, in) -> q.setParameters((Object) EntityId.of("a", in, "b", in))));
            calls.add(named("setParameters((Object) List)", (q, in) -> q.setParameters((Object) List.of(in, in))));
            calls.add(named("setParameters((Object) Object[])", (q, in) -> q.setParameters((Object) new Object[] { in, in })));
            calls.add(named("setParameters(bean)", (q, in) -> q.setParameters(inputs(in))));
            calls.add(named("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(in), List.of("a", "b"))));
            calls.add(named("setParameters(x, setter)", (q, in) -> q.setParameters(in, (sql, it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
            calls.add(named("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
            calls.add(named("addBatchParameters(List)", (q, in) -> q.addBatchParameters(List.of(Map.of("a", in, "b", in)))));

            calls.add(callable("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", in, "b", in))));
            calls.add(callable("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("a", in, "b", in))));
            calls.add(callable("setParameters(bean)", (q, in) -> q.setParameters(inputs(in))));
            calls.add(callable("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(in), List.of("a", "b"))));
            calls.add(callable("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
            return calls;
        }

        private AbstractQuery<?, ?> prepare(final Call call) throws SQLException {
            return call.name().startsWith("Named") ? JdbcUtil.prepareNamedQuery(ds, call.sql())
                    : call.name().startsWith("Callable") ? JdbcUtil.prepareCallableQuery(ds, call.sql()) : JdbcUtil.prepareQuery(ds, call.sql());
        }

        private static Throwable failureOnAnotherThread(final Throwables.Runnable<? extends Exception> action) throws InterruptedException {
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread other = new Thread(() -> {
                try {
                    action.run();
                } catch (final Throwable e) {
                    failure.set(e);
                }
            }, "not-the-owner");
            other.start();
            other.join();
            return failure.get();
        }

        @ParameterizedTest
        @MethodSource("calls")
        void aCallOnAnotherThreadLeavesTheOwnersQueryOpen(final Call call) throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
                 AbstractQuery<?, ?> q = prepare(call)) {
                final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });

                final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(q, input));

                assertInstanceOf(IllegalStateException.class, failure);
                assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
                assertFalse(q.isClosed);
                assertFalse(q.stmt.isClosed());
                assertEquals(2, input.available(), "the input must not be consumed");

                if (!(q instanceof CallableQuery)) {
                    assertEquals(1, q.setBytes(1, new byte[] { 3 }).setBytes(2, new byte[] { 4 }).update());
                }
                tran.commit();
            }
        }

        @ParameterizedTest
        @MethodSource("calls")
        void aCallAfterTheTransactionClosesOnlyAnAutoClosingQuery(final Call call) throws Exception {
            final AbstractQuery<?, ?> autoClosing;
            final AbstractQuery<?, ?> reusable;
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                autoClosing = prepare(call);
                reusable = prepare(call);
                reusable.closeAfterExecution(false);
                tran.commit();
            }
            final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });

            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> call.binding().accept(autoClosing, input));
            assertTrue(failure.getMessage().contains("has completed"), failure.getMessage());
            assertTrue(autoClosing.isClosed);

            final IllegalStateException reusableFailure = assertThrows(IllegalStateException.class, () -> call.binding().accept(reusable, input));
            assertEquals(failure.getMessage(), reusableFailure.getMessage());
            assertFalse(reusable.isClosed);
            assertEquals(2, input.available());
            reusable.close();
        }

        @ParameterizedTest
        @MethodSource("calls")
        void aFailedBindingOnTheOwnersThreadClosesTheQueryAndItsConnectionOnce(final Call call) throws Exception {
            final IOException readFailure = new IOException("read");
            final InputStream input = new InputStream() {
                @Override
                public int read() throws IOException {
                    throw readFailure;
                }
            };

            for (final boolean closeAfterExecution : new boolean[] { true, false }) {
                final AtomicInteger closed = new AtomicInteger();
                final AbstractQuery<?, ?> q = prepare(call);
                q.closeAfterExecution(closeAfterExecution);
                q.onClose(closed::incrementAndGet);
                final Connection connection = q.stmt.getConnection();

                final Throwable failure = assertThrows(Throwable.class, () -> call.binding().accept(q, input));

                assertSame(readFailure, failure.getCause(), () -> "unexpected failure: " + failure);
                assertEquals(1, closed.get());
                assertTrue(q.stmt.isClosed());
                assertTrue(connection.isClosed());
            }

            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                final AbstractQuery<?, ?> q = prepare(call);
                final Connection connection = q.stmt.getConnection();

                assertThrows(Throwable.class, () -> call.binding().accept(q, input));

                assertTrue(q.stmt.isClosed());
                assertFalse(connection.isClosed());
                assertEquals(1, JdbcUtil.prepareQuery(ds, "UPDATE t SET a = NULL").update());
            }
        }

        @Test
        void aKeptRejectionDoesNotRetainTheQuery() throws Exception {
            final AtomicReference<IllegalStateException> rejection = new AtomicReference<>();
            final WeakReference<PreparedQuery> pq = rejectedQuery(rejection);

            for (int i = 0; i < 50 && pq.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }

            assertTrue(rejection.get().getMessage().contains("has completed"), rejection.get().getMessage());
            assertNull(pq.get());
        }

        private WeakReference<PreparedQuery> rejectedQuery(final AtomicReference<IllegalStateException> rejection) throws SQLException {
            final PreparedQuery pq;
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
                pq.closeAfterExecution(false);
                tran.commit();
            }
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
            rejection.set(assertThrows(IllegalStateException.class, () -> pq.setParameters(new Object[] { input, input })));
            assertFalse(pq.isClosed);
            pq.close();
            return new WeakReference<>(pq);
        }

        @Test
        void theRejectionOfOneQueryClosesAnotherQueryItPassesThrough() throws Exception {
            final AtomicReference<AbstractQuery<?, ?>> passedThrough = new AtomicReference<>();
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
                 PreparedQuery rejecting = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?")) {
                final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

                final Throwable failure = failureOnAnotherThread(() -> {
                    final PreparedQuery outer = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?");
                    passedThrough.set(outer);
                    outer.settParameters(it -> rejecting.setParameters(new Object[] { input, input }));
                });

                assertInstanceOf(IllegalStateException.class, failure);
                assertTrue(passedThrough.get().isClosed);
                assertFalse(rejecting.isClosed);
            }
        }

        @Test
        void aSetterRethrowingItsWorkersRejectionClosesTheQuery() throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
                final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
                final AtomicReference<Throwable> rejection = new AtomicReference<>();

                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> pq.settParameters(it -> {
                    try {
                        rejection.set(failureOnAnotherThread(() -> it.setParameters(new Object[] { input, input })));
                    } catch (final InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    assertFalse(it.isClosed);
                    throw (IllegalStateException) rejection.get();
                }));

                assertSame(rejection.get(), thrown);
                assertTrue(pq.isClosed);
            }
        }

        @Test
        void theRejectionIsSerializableAndDoesNotAffectQueriesAfterwards() throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
                final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
                final Throwable rejection = failureOnAnotherThread(() -> pq.setParameters(new Object[] { input, input }));

                final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (var out = new ObjectOutputStream(bytes)) {
                    out.writeObject(rejection);
                }
                final IllegalStateException copy;
                try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                    copy = (IllegalStateException) in.readObject();
                }

                assertEquals(rejection.getMessage(), copy.getMessage());
                assertSame(copy, assertThrows(IllegalStateException.class, () -> pq.settParameters(it -> {
                    throw copy;
                })));
                assertTrue(pq.isClosed);
            }
        }

        private static final class BrokenCauseException extends RuntimeException {
            private static final long serialVersionUID = 1L;
            private final transient Throwable accessorFailure;

            BrokenCauseException(final Throwable accessorFailure) {
                this.accessorFailure = accessorFailure;
            }

            @Override
            public synchronized Throwable getCause() {
                throw JdbcFailures.<RuntimeException> rethrow(accessorFailure);
            }
        }

        @Test
        void aSettersExceptionWithAFailingCauseAccessorClosesTheQueryAndPropagates() throws Exception {
            for (final Throwable accessorFailure : List.of(new UnsupportedOperationException("getCause"), new NoClassDefFoundError("getCause"),
                    new IOException("undeclared"))) {
                final BrokenCauseException failure = new BrokenCauseException(accessorFailure);

                assertSame(failure, failureOfAClosingSetter(failure));
                assertArrayEquals(new Throwable[] { accessorFailure }, failure.getSuppressed());
            }
        }

        @Test
        void aVmErrorOfACauseAccessorTakesPrecedenceAndTheQueryIsClosed() throws Exception {
            final OutOfMemoryError vmError = new OutOfMemoryError("getCause");
            final BrokenCauseException failure = new BrokenCauseException(vmError);

            assertSame(vmError, failureOfAClosingSetter(failure));
            assertArrayEquals(new Throwable[] { failure }, vmError.getSuppressed());
        }

        private Throwable failureOfAClosingSetter(final RuntimeException setterFailure) throws SQLException {
            final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?");
            final Connection connection = pq.stmt.getConnection();

            final Throwable thrown = assertThrows(Throwable.class, () -> pq.settParameters(it -> {
                throw setterFailure;
            }));

            assertTrue(pq.isClosed);
            assertTrue(pq.stmt.isClosed());
            assertTrue(connection.isClosed());
            return thrown;
        }

        private static StreamRow row(final int n, final InputStream input) {
            final StreamRow row = new StreamRow();
            row.setN(n);
            row.setA(input);
            row.setB(input);
            return row;
        }

        private static Call positionalRow(final String name, final Throwables.BiConsumer<PreparedQuery, InputStream, SQLException> binding) {
            return new Call("PreparedQuery." + name, "UPDATE t SET n = ?, a = ?, b = ?", (q, input) -> binding.accept((PreparedQuery) q, input));
        }

        private static Call namedRow(final String name, final Throwables.BiConsumer<NamedQuery, InputStream, SQLException> binding) {
            return new Call("NamedQuery." + name, "UPDATE t SET n = :n, a = :a, b = :b", (q, input) -> binding.accept((NamedQuery) q, input));
        }

        static List<Call> rowCalls() {
            final List<Call> calls = new ArrayList<>();
            calls.add(positionalRow("setParameters(Object, Object, Object)", (q, in) -> q.setParameters(99, in, in)));
            calls.add(positionalRow("setParameters(Object[])", (q, in) -> q.setParameters(new Object[] { 99, in, in })));
            calls.add(positionalRow("setParameters(List)", (q, in) -> q.setParameters(List.of(99, in, in))));
            calls.add(positionalRow("setParameters(List, Class)", (q, in) -> q.setParameters(List.of(99, in, in), Object.class)));
            calls.add(positionalRow("setParametersFrom(Object[])", (q, in) -> q.setParametersFrom(1, new Object[] { 99, in, in })));
            calls.add(positionalRow("setParameters(setter)", (q, in) -> q.setParameters(stmt -> {
                stmt.setInt(1, 99);
                q.setObjectForIndices(in, 2, 3);
            })));
            calls.add(positionalRow("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setInt(1, 99).setObjectForIndices(in, 2, 3))));
            calls.add(positionalRow("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setInt(1, 99).setObjectForIndices(x, 2, 3))));

            calls.add(namedRow("setParameters(Map)", (q, in) -> q.setParameters(Map.of("n", 99, "a", in, "b", in))));
            calls.add(namedRow("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("n", 99, "a", in, "b", in))));
            calls.add(namedRow("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("n", 99, "a", in, "b", in))));
            calls.add(namedRow("setParameters(bean)", (q, in) -> q.setParameters(row(99, in))));
            calls.add(namedRow("setParameters(bean, names)", (q, in) -> q.setParameters(row(99, in), List.of("n", "a", "b"))));
            calls.add(namedRow("setParameters(x, setter)", (q, in) -> q.setParameters(in, (sql, it, x) -> it.setInt("n", 99).setObjectForIndices(x, 2, 3))));
            return calls;
        }

        @ParameterizedTest
        @MethodSource("rowCalls")
        void aRejectedCallOnAnotherThreadLeavesTheOwnersValuesBound(final Call call) throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
                 AbstractQuery<?, ?> q = prepare(call)) {
                q.setInt(1, 3).setBytes(2, new byte[] { 4 }).setBytes(3, new byte[] { 5 });

                final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(q, new ByteArrayInputStream(new byte[] { 9 })));

                assertInstanceOf(IllegalStateException.class, failure);
                assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
                assertEquals(1, q.update());
                final Object[] stored = JdbcUtil.prepareQuery(ds, "SELECT n, a, b FROM t")
                        .findOnlyOne(rs -> new Object[] { rs.getInt(1), rs.getBytes(2), rs.getBytes(3) })
                        .orElseThrow();
                assertArrayEquals(new Object[] { 3, new byte[] { 4 }, new byte[] { 5 } }, stored);
            }
        }

        @ParameterizedTest
        @MethodSource("rowCalls")
        void theSameCallOnTheOwnersThreadBindsEveryValue(final Call call) throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
                 AbstractQuery<?, ?> q = prepare(call)) {
                call.binding().accept(q, new ByteArrayInputStream(new byte[] { 9 }));

                assertEquals(1, q.update());
                final Object[] stored = JdbcUtil.prepareQuery(ds, "SELECT n, a, b FROM t")
                        .findOnlyOne(rs -> new Object[] { rs.getInt(1), rs.getBytes(2), rs.getBytes(3) })
                        .orElseThrow();
                assertArrayEquals(new Object[] { 99, new byte[] { 9 }, new byte[] { 9 } }, stored);
            }
        }

        static List<Call> plainValueCalls() {
            final List<Call> calls = new ArrayList<>();
            calls.add(positional("setParameters(2 Strings)", (q, in) -> q.setParameters("1", "2")));
            calls.add(positional("setParameters(3 Strings)", (q, in) -> q.setParameters("1", "2", "3")));
            calls.add(positional("setParameters(4 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4")));
            calls.add(positional("setParameters(5 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5")));
            calls.add(positional("setParameters(6 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5", "6")));
            calls.add(positional("setParameters(7 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5", "6", "7")));
            calls.add(positional("setParameters(3 Objects)", (q, in) -> q.setParameters(1, 2, 3)));
            calls.add(positional("setParameters(4 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4)));
            calls.add(positional("setParameters(5 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5)));
            calls.add(positional("setParameters(6 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6)));
            calls.add(positional("setParameters(7 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7)));
            calls.add(positional("setParameters(8 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7, 8)));
            calls.add(positional("setParameters(9 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7, 8, 9)));
            calls.add(positional("setParameters(int[])", (q, in) -> q.setParameters(new int[] { 1 })));
            calls.add(positional("setParameters(long[])", (q, in) -> q.setParameters(new long[] { 1 })));
            calls.add(positional("setParameters(String[])", (q, in) -> q.setParameters(new String[] { "1" })));
            calls.add(positional("setParameters(Integer[])", (q, in) -> q.setParameters(new Integer[] { 1 })));
            calls.add(positional("setParameters(List)", (q, in) -> q.setParameters(List.of(1))));
            calls.add(positional("setParameters(List, Class)", (q, in) -> q.setParameters(List.of(1), Integer.class)));
            calls.add(positional("setParametersFrom(int[])", (q, in) -> q.setParametersFrom(2, new int[] { 1 })));
            calls.add(positional("setParametersFrom(long[])", (q, in) -> q.setParametersFrom(2, new long[] { 1 })));
            calls.add(positional("setParametersFrom(String[])", (q, in) -> q.setParametersFrom(2, new String[] { "1" })));
            calls.add(positional("setParametersFrom(Integer[])", (q, in) -> q.setParametersFrom(2, new Integer[] { 1 })));
            calls.add(positional("setParametersFrom(List)", (q, in) -> q.setParametersFrom(2, List.of(1))));
            calls.add(positional("setParametersFrom(List, Class)", (q, in) -> q.setParametersFrom(2, List.of(1), Integer.class)));
            calls.add(positional("setParameters(setter)", (q, in) -> q.setParameters(stmt -> stmt.setInt(1, 1))));
            calls.add(positional("setParameters(x, setter)", (q, in) -> q.setParameters(1, (stmt, x) -> stmt.setInt(1, x))));
            calls.add(positional("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setInt(1, 1))));
            calls.add(positional("settParameters(x, setter)", (q, in) -> q.settParameters(1, (it, x) -> it.setInt(1, x))));

            calls.add(named("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", 1))));
            calls.add(named("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("a", 1))));
            calls.add(named("setParameters(Object)", (q, in) -> q.setParameters((Object) Map.of("a", 1))));
            calls.add(named("setParameters(bean)", (q, in) -> q.setParameters(inputs(null))));
            calls.add(named("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(null), List.of("a"))));
            calls.add(named("setParameters(x, setter)", (q, in) -> q.setParameters(1, (sql, it, x) -> it.setInt("a", x))));

            calls.add(callable("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", 1))));
            calls.add(callable("setParameters(Object)", (q, in) -> q.setParameters((Object) Map.of("a", 1))));
            calls.add(callable("setParameters(bean)", (q, in) -> q.setParameters(inputs(null))));
            calls.add(callable("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(null), List.of("a"))));

            calls.add(positional("setParameters((Object[]) null)", (q, in) -> q.setParameters((Object[]) null)));
            calls.add(positional("setParameters((Collection) null)", (q, in) -> q.setParameters((Collection<?>) null)));
            calls.add(positional("setParametersFrom(0, int[])", (q, in) -> q.setParametersFrom(0, new int[] { 1 })));
            calls.add(positional("setParameters((setter) null)", (q, in) -> q.setParameters((Jdbc.ParametersSetter<PreparedStatement>) null)));
            calls.add(positional("settParameters((setter) null)", (q, in) -> q.settParameters((Jdbc.ParametersSetter<PreparedQuery>) null)));
            calls.add(named("setParameters((Map) null)", (q, in) -> q.setParameters((Map<String, ?>) null)));
            calls.add(named("setParameters((Object) null)", (q, in) -> q.setParameters((Object) null)));
            calls.add(named("setParameters(null, names)", (q, in) -> q.setParameters(null, List.of("a"))));
            calls.add(callable("setParameters((Map) null)", (q, in) -> q.setParameters((Map<String, ?>) null)));
            calls.add(callable("setParameters((Object) null)", (q, in) -> q.setParameters((Object) null)));
            calls.add(callable("setParameters(null, names)", (q, in) -> q.setParameters(null, List.of("a"))));
            return calls;
        }

        @ParameterizedTest
        @MethodSource("plainValueCalls")
        void aCallOnAnotherThreadIsRejectedBeforeItReachesTheStatement(final Call call) throws Exception {
            final List<String> statementCalls = Collections.synchronizedList(new ArrayList<>());
            final DataSource recording = recordingDataSource(statementCalls);

            try (SqlTransaction tran = JdbcUtil.beginTransaction(recording);
                 AbstractQuery<?, ?> q = call.name().startsWith("Named") ? JdbcUtil.prepareNamedQuery(recording, call.sql())
                         : call.name().startsWith("Callable") ? JdbcUtil.prepareCallableQuery(recording, call.sql())
                                 : JdbcUtil.prepareQuery(recording, call.sql())) {
                q.setObject(1, null);
                assertTrue(statementCalls.contains("setObject"), "the statement must be recorded: " + statementCalls);
                statementCalls.clear();

                final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(q, null));

                assertInstanceOf(IllegalStateException.class, failure);
                assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
                assertEquals(List.of(), statementCalls);
                assertFalse(q.isClosed);
            }
        }

        private DataSource recordingDataSource(final List<String> statementCalls) {
            final BiFunction<String, Object, Object> record = (name, value) -> {
                statementCalls.add(name);
                return value;
            };

            return forward(DataSource.class, ds,
                    (getter, connection) -> connection instanceof final Connection c ? forward(Connection.class, c, (method, result) -> switch (result) {
                        case final CallableStatement statement -> forward(CallableStatement.class, statement, record);
                        case final PreparedStatement statement -> forward(PreparedStatement.class, statement, record);
                        case null, default -> result;
                    }) : connection);
        }

        private static <T> T forward(final Class<T> type, final T target, final BiFunction<String, Object, Object> onReturn) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
                if (method.getName().equals("equals")) {
                    return proxy == args[0];
                }
                try {
                    return onReturn.apply(method.getName(), method.invoke(target, args));
                } catch (final InvocationTargetException e) {
                    throw e.getCause();
                }
            }));
        }

        @Test
        void aClosedQueryIsStillReportedByTheStatement() throws Exception {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
                pq.close();

                assertThrows(SQLException.class, () -> pq.setParameters(new int[] { 1, 2 }));
                assertInstanceOf(SQLException.class, failureOnAnotherThread(() -> pq.setParameters(new int[] { 1, 2 })));
            }
        }

        @Test
        void aQueryOutsideATransactionCanBeBoundOnAnotherThread() throws Exception {
            try (PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET n = ?, a = ?, b = ?")) {
                final InputStream input = new ByteArrayInputStream(new byte[] { 9 });

                assertNull(failureOnAnotherThread(() -> pq.setParameters(99, input, input)));
                assertEquals(1, pq.update());
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 0, 1, 14, 15, 16, 17, 1000 })
        void aRejectionIsRecognizedHoweverOftenItIsWrapped(final int wrappers) throws Exception {
            final PreparedQuery pq = reusableQueryOfACompletedTransaction();
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

            final RuntimeException failure = assertThrows(RuntimeException.class, () -> pq.settParameters(it -> {
                try {
                    it.setParameters(new Object[] { input, input });
                } catch (final IllegalStateException e) {
                    RuntimeException wrapped = e;
                    for (int i = 0; i < wrappers; i++) {
                        wrapped = new RuntimeException("wrapper", wrapped);
                    }
                    throw wrapped;
                }
            }));

            Throwable root = failure;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            assertTrue(root.getMessage().contains("has completed"), root.getMessage());
            assertFalse(pq.isClosed);
            pq.close();
        }

        @Test
        void aWrappedRejectionIsRecognizedWithASingleReadOfEachCause() throws Exception {
            try (PreparedQuery pq = reusableQueryOfACompletedTransaction()) {
                final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
                final AtomicInteger reads = new AtomicInteger();
                final SQLException failure = assertThrows(SQLException.class, () -> pq.settParameters(it -> {
                    try {
                        it.setParameters(new Object[] { input, input });
                    } catch (final IllegalStateException rejection) {
                        throw new SQLException("setter", new RuntimeException(rejection)) {
                            private static final long serialVersionUID = 1L;

                            @Override
                            public synchronized Throwable getCause() {
                                if (reads.incrementAndGet() > 1) {
                                    throw new IllegalStateException("cause already read");
                                }
                                return super.getCause();
                            }
                        };
                    }
                }));

                assertEquals("setter", failure.getMessage());
                assertEquals(1, reads.get());
                assertEquals(0, failure.getSuppressed().length);
                assertFalse(pq.isClosed);
            }
        }

        @Test
        void aNamedSetterWrappingARejectionInSQLExceptionLeavesTheReusableQueryOpen() throws Exception {
            final NamedQuery nq;
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                nq = JdbcUtil.prepareNamedQuery(ds, "UPDATE t SET a = :a, b = :b");
                nq.closeAfterExecution(false);
                tran.commit();
            }
            try (nq) {
                final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
                final SQLException failure = assertThrows(SQLException.class, () -> nq.setParameters(input, (sql, it, value) -> {
                    try {
                        it.setParameters(Map.of("a", value, "b", value));
                    } catch (final IllegalStateException rejection) {
                        throw new SQLException("setter", rejection);
                    }
                }));
                assertTrue(failure.getCause().getMessage().contains("has completed"));
                assertFalse(nq.isClosed);
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 0, 1, 2, 5, 20 })
        void aCyclicCauseChainWithoutARejectionClosesTheQuery(final int exceptionsBeforeTheCycle) throws Exception {
            for (final int cycleLength : new int[] { 2, 3, 7, 40 }) {
                final RuntimeException first = new RuntimeException("first of the cycle");
                RuntimeException chain = first;
                for (int i = 1; i < cycleLength; i++) {
                    chain = new RuntimeException("in the cycle", chain);
                }
                first.initCause(chain);
                for (int i = 0; i < exceptionsBeforeTheCycle; i++) {
                    chain = new RuntimeException("before the cycle", chain);
                }
                final RuntimeException failure = chain;

                assertSame(failure, assertTimeoutPreemptively(Duration.ofSeconds(20), () -> failureOfAClosingSetter(failure)));
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 3, 20 })
        void aRejectionInsideACyclicCauseChainIsRecognized(final int wrappers) throws Exception {
            final PreparedQuery pq = reusableQueryOfACompletedTransaction();
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

            assertThrows(RuntimeException.class, () -> pq.settParameters(it -> {
                try {
                    it.setParameters(new Object[] { input, input });
                } catch (final IllegalStateException e) {
                    RuntimeException wrapped = e;
                    for (int i = 0; i < wrappers; i++) {
                        wrapped = new RuntimeException("wrapper", wrapped);
                    }
                    e.initCause(wrapped);
                    throw wrapped;
                }
            }));

            assertFalse(pq.isClosed);
            pq.close();
        }

        private PreparedQuery reusableQueryOfACompletedTransaction() throws SQLException {
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
                pq.closeAfterExecution(false);
                tran.commit();
                return pq;
            }
        }
    }
}
