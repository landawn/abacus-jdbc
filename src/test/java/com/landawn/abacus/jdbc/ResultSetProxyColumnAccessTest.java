/*
 * Copyright (c) 2025, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atMostOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Calendar;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;

class ResultSetProxyColumnAccessTest extends ResultSetProxyTestSupport {

    private static final Timestamp EXPECTED_FOREIGN_TIMESTAMP = Timestamp.valueOf("2026-12-15 10:20:30.123456789");

    private static Class<?> foreignTimestampType;

    @BeforeAll
    static void defineForeignTimestampType() {
        // Same name as the driver class, defined by a loader that does not see this library's copy of the Oracle driver.
        foreignTimestampType = new ByteBuddy().subclass(Object.class)
                .name("oracle.sql.TIMESTAMP")
                .make()
                .load(ClassLoader.getPlatformClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
    }

    // -------------------------------------------------------------------------
    // Typed column getters & delegation
    // -------------------------------------------------------------------------

    @Test
    void testWasNull() throws SQLException {
        when(delegate.wasNull()).thenReturn(true);
        assertTrue(proxy.wasNull());
        verify(delegate).wasNull();
    }

    @Test
    void proxyPreservesDriverNullArgumentExceptions() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final NullPointerException failure = new NullPointerException("driver requires a column label");
        when(raw.getString((String) null)).thenThrow(failure);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertSame(failure, assertThrows(NullPointerException.class, () -> wrapped.getString((String) null)));
        verify(raw).getString((String) null);
    }

    @Test
    void testFindColumn() throws SQLException {
        when(delegate.findColumn("col")).thenReturn(3);
        assertEquals(3, proxy.findColumn("col"));
    }

    @Test
    void testGetStringByLabel() throws SQLException {
        when(delegate.getString("col")).thenReturn("value");
        assertEquals("value", proxy.getString("col"));
    }

    @Test
    void testGetBooleanByLabel() throws SQLException {
        when(delegate.getBoolean("flag")).thenReturn(true);
        assertTrue(proxy.getBoolean("flag"));
    }

    @Test
    void testGetByteByLabel() throws SQLException {
        when(delegate.getByte("b")).thenReturn((byte) 7);
        assertEquals((byte) 7, proxy.getByte("b"));
    }

    @Test
    void testGetShortByLabel() throws SQLException {
        when(delegate.getShort("s")).thenReturn((short) 100);
        assertEquals((short) 100, proxy.getShort("s"));
    }

    @Test
    void testGetIntByLabel() throws SQLException {
        when(delegate.getInt("id")).thenReturn(42);
        assertEquals(42, proxy.getInt("id"));
    }

    @Test
    void testGetLongByLabel() throws SQLException {
        when(delegate.getLong("lng")).thenReturn(1000L);
        assertEquals(1000L, proxy.getLong("lng"));
    }

    @Test
    void testGetFloatByLabel() throws SQLException {
        when(delegate.getFloat("f")).thenReturn(1.5f);
        assertEquals(1.5f, proxy.getFloat("f"), 0.001f);
    }

    @Test
    void testGetDoubleByLabel() throws SQLException {
        when(delegate.getDouble("d")).thenReturn(3.14);
        assertEquals(3.14, proxy.getDouble("d"), 0.001);
    }

    @Test
    @SuppressWarnings("deprecation")
    void testGetBigDecimal_WithScale() throws SQLException {
        final BigDecimal bd = new BigDecimal("123.45");
        when(delegate.getBigDecimal(1, 2)).thenReturn(bd);
        assertEquals(bd, proxy.getBigDecimal(1, 2));
        verify(delegate).getBigDecimal(1, 2);
    }

    @Test
    @SuppressWarnings("deprecation")
    void testGetBigDecimalByLabel_WithScale() throws SQLException {
        final BigDecimal bd = new BigDecimal("99.12");
        when(delegate.getBigDecimal("price", 2)).thenReturn(bd);
        assertEquals(bd, proxy.getBigDecimal("price", 2));
        verify(delegate).getBigDecimal("price", 2);
    }

    @Test
    void testGetBigDecimalByLabel() throws SQLException {
        final BigDecimal bd = new BigDecimal("123.45");
        when(delegate.getBigDecimal("bd")).thenReturn(bd);
        assertEquals(bd, proxy.getBigDecimal("bd"));
    }

    @Test
    void testGetBytesByLabel() throws SQLException {
        final byte[] data = { 1, 2, 3 };
        when(delegate.getBytes("bytes")).thenReturn(data);
        assertArrayEquals(data, proxy.getBytes("bytes"));
    }

    @Test
    void testGetDateByLabel() throws SQLException {
        final Date date = new Date(System.currentTimeMillis());
        when(delegate.getDate("dt")).thenReturn(date);
        assertEquals(date, proxy.getDate("dt"));
    }

    @Test
    void testGetDate_ByIndex_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Date date = new Date(System.currentTimeMillis());
        when(delegate.getDate(1, cal)).thenReturn(date);
        assertEquals(date, proxy.getDate(1, cal));
    }

    @Test
    void testGetDate_ByLabel_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Date date = new Date(System.currentTimeMillis());
        when(delegate.getDate("col", cal)).thenReturn(date);
        assertEquals(date, proxy.getDate("col", cal));
    }

    @Test
    void testGetTimeByLabel() throws SQLException {
        final Time time = new Time(System.currentTimeMillis());
        when(delegate.getTime("t")).thenReturn(time);
        assertEquals(time, proxy.getTime("t"));
    }

    @Test
    void testGetTime_ByIndex_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Time time = new Time(System.currentTimeMillis());
        when(delegate.getTime(1, cal)).thenReturn(time);
        assertEquals(time, proxy.getTime(1, cal));
    }

    @Test
    void testGetTime_ByLabel_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Time time = new Time(System.currentTimeMillis());
        when(delegate.getTime("col", cal)).thenReturn(time);
        assertEquals(time, proxy.getTime("col", cal));
    }

    @Test
    void testGetTimestampByLabel() throws SQLException {
        final Timestamp ts = new Timestamp(System.currentTimeMillis());
        when(delegate.getTimestamp("ts")).thenReturn(ts);
        assertEquals(ts, proxy.getTimestamp("ts"));
    }

    @Test
    void testGetTimestamp_ByIndex_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Timestamp ts = new Timestamp(System.currentTimeMillis());
        when(delegate.getTimestamp(1, cal)).thenReturn(ts);
        assertEquals(ts, proxy.getTimestamp(1, cal));
    }

    @Test
    void testGetTimestamp_ByLabel_WithCalendar() throws SQLException {
        final Calendar cal = Calendar.getInstance();
        final Timestamp ts = new Timestamp(System.currentTimeMillis());
        when(delegate.getTimestamp("col", cal)).thenReturn(ts);
        assertEquals(ts, proxy.getTimestamp("col", cal));
    }

    @Test
    void testGetAsciiStreamByIndex() throws SQLException {
        final InputStream is = new ByteArrayInputStream("data".getBytes());
        when(delegate.getAsciiStream(1)).thenReturn(is);
        assertSame(is, proxy.getAsciiStream(1));
    }

    @Test
    void testGetAsciiStreamByLabel() throws SQLException {
        final InputStream is = new ByteArrayInputStream("text".getBytes());
        when(delegate.getAsciiStream("col")).thenReturn(is);
        assertSame(is, proxy.getAsciiStream("col"));
        verify(delegate).getAsciiStream("col");
    }

    @Test
    @SuppressWarnings("deprecation")
    void testGetUnicodeStreamByIndex() throws SQLException {
        final InputStream is = new ByteArrayInputStream("data".getBytes());
        when(delegate.getUnicodeStream(1)).thenReturn(is);
        assertSame(is, proxy.getUnicodeStream(1));
        verify(delegate).getUnicodeStream(1);
    }

    @Test
    @SuppressWarnings("deprecation")
    void testGetUnicodeStreamByLabel() throws SQLException {
        final InputStream is = new ByteArrayInputStream("unicode".getBytes());
        when(delegate.getUnicodeStream("col")).thenReturn(is);
        assertSame(is, proxy.getUnicodeStream("col"));
        verify(delegate).getUnicodeStream("col");
    }

    @Test
    void testGetBinaryStreamByIndex() throws SQLException {
        final InputStream is = new ByteArrayInputStream(new byte[] { 1, 2 });
        when(delegate.getBinaryStream(1)).thenReturn(is);
        assertSame(is, proxy.getBinaryStream(1));
    }

    @Test
    void testGetBinaryStreamByLabel() throws SQLException {
        final InputStream is = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        when(delegate.getBinaryStream("col")).thenReturn(is);
        assertSame(is, proxy.getBinaryStream("col"));
        verify(delegate).getBinaryStream("col");
    }

    @Test
    void testGetCharacterStreamByIndex() throws SQLException {
        final Reader reader = new StringReader("data");
        when(delegate.getCharacterStream(1)).thenReturn(reader);
        assertSame(reader, proxy.getCharacterStream(1));
    }

    @Test
    void testGetCharacterStreamByLabel() throws SQLException {
        final Reader reader = new StringReader("data");
        when(delegate.getCharacterStream("col")).thenReturn(reader);
        assertSame(reader, proxy.getCharacterStream("col"));
    }

    @Test
    void testGetRef_ByIndex() throws SQLException {
        final Ref ref = mock(Ref.class);
        when(delegate.getRef(1)).thenReturn(ref);
        assertSame(ref, proxy.getRef(1));
    }

    @Test
    void testGetRef_ByLabel() throws SQLException {
        final Ref ref = mock(Ref.class);
        when(delegate.getRef("col")).thenReturn(ref);
        assertSame(ref, proxy.getRef("col"));
    }

    @Test
    void testGetBlob_ByIndex() throws SQLException {
        final Blob blob = mock(Blob.class);
        when(delegate.getBlob(1)).thenReturn(blob);
        assertSame(blob, proxy.getBlob(1));
    }

    @Test
    void testGetBlob_ByLabel() throws SQLException {
        final Blob blob = mock(Blob.class);
        when(delegate.getBlob("col")).thenReturn(blob);
        assertSame(blob, proxy.getBlob("col"));
    }

    @Test
    void testGetClob_ByIndex() throws SQLException {
        final Clob clob = mock(Clob.class);
        when(delegate.getClob(1)).thenReturn(clob);
        assertSame(clob, proxy.getClob(1));
    }

    @Test
    void testGetClob_ByLabel() throws SQLException {
        final Clob clob = mock(Clob.class);
        when(delegate.getClob("col")).thenReturn(clob);
        assertSame(clob, proxy.getClob("col"));
    }

    @Test
    void testGetArray_ByIndex() throws SQLException {
        final Array array = mock(Array.class);
        when(delegate.getArray(1)).thenReturn(array);
        assertSame(array, proxy.getArray(1));
    }

    @Test
    void testGetArray_ByLabel() throws SQLException {
        final Array array = mock(Array.class);
        when(delegate.getArray("col")).thenReturn(array);
        assertSame(array, proxy.getArray("col"));
    }

    @Test
    void testGetURL_ByIndex() throws Exception {
        final URL url = new URL("https://example.com");
        when(delegate.getURL(1)).thenReturn(url);
        assertEquals(url, proxy.getURL(1));
    }

    @Test
    void testGetURL_ByLabel() throws Exception {
        final URL url = new URL("https://example.com");
        when(delegate.getURL("col")).thenReturn(url);
        assertEquals(url, proxy.getURL("col"));
    }

    @Test
    void testGetRowId_ByIndex() throws SQLException {
        final RowId rowId = mock(RowId.class);
        when(delegate.getRowId(1)).thenReturn(rowId);
        assertSame(rowId, proxy.getRowId(1));
    }

    @Test
    void testGetRowId_ByLabel() throws SQLException {
        final RowId rowId = mock(RowId.class);
        when(delegate.getRowId("col")).thenReturn(rowId);
        assertSame(rowId, proxy.getRowId("col"));
    }

    @Test
    void testGetNClob_ByIndex() throws SQLException {
        final NClob nclob = mock(NClob.class);
        when(delegate.getNClob(1)).thenReturn(nclob);
        assertSame(nclob, proxy.getNClob(1));
    }

    @Test
    void testGetNClob_ByLabel() throws SQLException {
        final NClob nclob = mock(NClob.class);
        when(delegate.getNClob("col")).thenReturn(nclob);
        assertSame(nclob, proxy.getNClob("col"));
    }

    @Test
    void testGetSQLXML_ByIndex() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        when(delegate.getSQLXML(1)).thenReturn(xml);
        assertSame(xml, proxy.getSQLXML(1));
    }

    @Test
    void testGetSQLXML_ByLabel() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        when(delegate.getSQLXML("col")).thenReturn(xml);
        assertSame(xml, proxy.getSQLXML("col"));
    }

    @Test
    void testGetNString_ByIndex() throws SQLException {
        when(delegate.getNString(1)).thenReturn("ns");
        assertEquals("ns", proxy.getNString(1));
    }

    @Test
    void testGetNString_ByLabel() throws SQLException {
        when(delegate.getNString("col")).thenReturn("ns2");
        assertEquals("ns2", proxy.getNString("col"));
    }

    @Test
    void testGetNCharacterStream_ByIndex() throws SQLException {
        final Reader reader = new StringReader("text");
        when(delegate.getNCharacterStream(1)).thenReturn(reader);
        assertSame(reader, proxy.getNCharacterStream(1));
    }

    @Test
    void testGetNCharacterStream_ByLabel() throws SQLException {
        final Reader reader = new StringReader("text");
        when(delegate.getNCharacterStream("col")).thenReturn(reader);
        assertSame(reader, proxy.getNCharacterStream("col"));
    }

    // -------------------------------------------------------------------------
    // Getter selection & polymorphic columns
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "  ", " java.lang.Object ", "java.io.Serializable" })
    void genericClassDoesNotNarrowLaterRowsToDates(final String className) throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(className);
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(date, timestamp, "text");

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame(date, wrapped.getObject(1));
        assertSame(timestamp, wrapped.getObject("value"));
        assertEquals("text", wrapped.getObject(1));
        verify(raw, never()).getDate(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void utilDateColumnPreservesTimeAndNanosOnLaterRows(final boolean byLabel) throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn("java.util.Date");
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(date, timestamp);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame(date, byLabel ? wrapped.getObject("value") : wrapped.getObject(1));
        assertSame(timestamp, byLabel ? wrapped.getObject("value") : wrapped.getObject(1));
        verify(raw, never()).getDate(1);
    }

    @Test
    void paddedTimestampClassPreservesTimeForDirectAndProxyReads() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(" java.sql.Timestamp ");
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(Date.valueOf("2026-01-01"));
        when(raw.getTimestamp(1)).thenReturn(timestamp);

        assertSame(timestamp, JdbcUtil.getColumnValue(raw, 1));
        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame(timestamp, wrapped.getObject("value"));
        assertSame(timestamp, wrapped.getObject(1));
    }

    @Test
    void readingLobsAfterAnotherColumnDoesNotRequireMoreMetadata() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Blob blob = mock(Blob.class);
        final Clob clob = mock(Clob.class);
        final byte[] bytes = { 5, 8 };
        when(raw.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata already read"));
        when(metadata.getColumnCount()).thenReturn(3);
        when(raw.getObject(1)).thenReturn("name");
        when(raw.getObject(2)).thenReturn(blob);
        when(raw.getObject(3)).thenReturn(clob);
        when(blob.length()).thenReturn(2L);
        when(blob.getBytes(1, 2)).thenReturn(bytes);
        when(clob.length()).thenReturn(3L);
        when(clob.getSubString(1, 3)).thenReturn("abc");

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertEquals("name", wrapped.getObject(1));
        assertArrayEquals(bytes, (byte[]) wrapped.getObject(2));
        assertEquals("abc", wrapped.getObject(3));
        verify(blob).free();
        verify(clob).free();
        verify(raw).getMetaData();
    }

    @Test
    void labelReadWithoutMetadataDoesNotForceLaterRowsThroughGetDate() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final Date date = Date.valueOf("2025-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2025-01-01 01:23:45.123");
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(date, timestamp, "text");

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame(date, wrapped.getObject("value"));
        assertSame(timestamp, wrapped.getObject("value"));
        assertEquals("text", wrapped.getObject("value"));
        verify(raw, never()).getDate(1);
        verify(raw).findColumn("value");
    }

    @Test
    @Tag("integration")
    void aDateInTheFirstRowDoesNotForceLaterJavaObjectsThroughGetDate() throws Exception {
        final Date date = Date.valueOf("2026-01-02");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-03 12:34:56.123456789");

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:polymorphic_column");
             Statement statement = connection.createStatement()) {
            statement.execute("create table items (id integer, payload java_object)");
            try (PreparedStatement insert = connection.prepareStatement("insert into items values (?, ?)")) {
                int id = 0;
                for (final Object value : new Object[] { date, timestamp, "text", null }) {
                    insert.setInt(1, ++id);
                    insert.setObject(2, value, Types.JAVA_OBJECT);
                    insert.executeUpdate();
                }
            }

            for (final boolean byLabel : new boolean[] { false, true }) {
                try (ResultSet result = ResultSetProxy.wrap(statement.executeQuery("select payload from items order by id"))) {
                    assertEquals(Object.class.getName(), result.getMetaData().getColumnClassName(1));
                    assertTrue(result.next());
                    assertEquals(date, readPayload(result, byLabel));
                    assertTrue(result.next());
                    final Object actualTimestamp = readPayload(result, byLabel);
                    assertInstanceOf(Timestamp.class, actualTimestamp);
                    assertEquals(timestamp, actualTimestamp);
                    assertTrue(result.next());
                    assertEquals("text", readPayload(result, byLabel));
                    assertTrue(result.next());
                    assertNull(readPayload(result, byLabel));
                }
            }
        }
    }

    @Test
    void oracleTemporalTypesInFirstRowOfPolymorphicColumnDoNotForceLaterRowsThroughDateOrTimestampGetters() throws Exception {
        final Date sqlDate = Date.valueOf("2026-01-02");
        final Timestamp sqlTimestamp = Timestamp.valueOf("2026-01-03 12:34:56.123");

        for (final Object firstRowOracleVal : new Object[] { new oracle.sql.TIMESTAMP(sqlTimestamp), new oracle.sql.TIMESTAMPTZ(),
                new oracle.sql.TIMESTAMPLTZ(), new oracle.sql.DATE(sqlDate) }) {
            for (final boolean byLabel : new boolean[] { false, true }) {
                final ResultSet raw = mock(ResultSet.class);
                final ResultSetMetaData meta = mock(ResultSetMetaData.class);
                when(raw.getMetaData()).thenReturn(meta);
                when(meta.getColumnCount()).thenReturn(1);
                when(meta.getColumnClassName(1)).thenReturn(Object.class.getName());
                when(raw.findColumn("payload")).thenReturn(1);
                when(raw.getObject(1)).thenReturn(firstRowOracleVal, "second-row-text");
                when(raw.getTimestamp(1)).thenReturn(sqlTimestamp);
                when(raw.getDate(1)).thenReturn(sqlDate);

                final ResultSet result = ResultSetProxy.wrap(raw);
                final Object row1 = readPayload(result, byLabel);
                if (firstRowOracleVal instanceof oracle.sql.DATE) {
                    assertEquals(sqlDate, row1);
                } else {
                    assertEquals(sqlTimestamp, row1);
                }

                // Row 2 holds a String in the polymorphic column; it must be read via getObject(1), not getDate/getTimestamp.
                assertEquals("second-row-text", readPayload(result, byLabel));
                verify(raw, atMostOnce()).getTimestamp(1);
                verify(raw, atMostOnce()).getDate(1);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Foreign Oracle driver copy (different classloader) compatibility
    // -------------------------------------------------------------------------

    @Test
    void foreignOracleTimestampTypeIsNotLibraryDatum() {
        assertFalse(oracle.sql.Datum.class.isAssignableFrom(foreignTimestampType));
    }

    @Test
    void getObjectByIndex_timestampColumn_readsForeignOracleTimestampThroughDriver() throws Exception {
        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, ResultSetProxy.wrap(delegateWithForeignTimestampColumn("oracle.sql.TIMESTAMP")).getObject(1));
    }

    @Test
    void getObjectByLabel_timestampColumn_readsForeignOracleTimestampThroughDriver() throws Exception {
        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, ResultSetProxy.wrap(delegateWithForeignTimestampColumn("oracle.sql.TIMESTAMP")).getObject("created"));
    }

    @Test
    void getObject_genericColumn_readsEveryForeignOracleTimestampThroughDriver() throws Exception {
        final ResultSet raw = delegateWithForeignTimestampColumn("java.lang.Object");
        when(raw.getObject(1)).thenReturn("first", foreignTimestamp(), foreignTimestamp());
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertEquals("first", wrapped.getObject(1));
        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, wrapped.getObject(1));
        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, wrapped.getObject("created"));
    }

    @Test
    void getObject_nullMetadata_readsForeignOracleTimestampThroughDriver() throws SQLException, ReflectiveOperationException {
        final ResultSet raw = mock(ResultSet.class);
        when(raw.getMetaData()).thenReturn(null);
        when(raw.findColumn("created")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(foreignTimestamp());
        when(raw.getTimestamp(1)).thenReturn(EXPECTED_FOREIGN_TIMESTAMP);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, wrapped.getObject(1));
        assertEquals(EXPECTED_FOREIGN_TIMESTAMP, wrapped.getObject("created"));
    }

    private static Object readPayload(final ResultSet result, final boolean byLabel) throws Exception {
        return byLabel ? result.getObject("payload") : result.getObject(1);
    }

    private static Object foreignTimestamp() throws ReflectiveOperationException {
        return foreignTimestampType.getDeclaredConstructor().newInstance();
    }

    private static ResultSet delegateWithForeignTimestampColumn(final String columnClassName) throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(columnClassName);
        when(raw.findColumn("created")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(foreignTimestamp());
        when(raw.getTimestamp(1)).thenReturn(EXPECTED_FOREIGN_TIMESTAMP);
        return raw;
    }
}
