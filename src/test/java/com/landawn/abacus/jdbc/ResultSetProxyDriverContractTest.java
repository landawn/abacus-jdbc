package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Time;
import java.sql.Timestamp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResultSetProxyDriverContractTest extends ResultSetProxyTestSupport {

    @Test
    void indexedNumericReadsPreserveTheColumnAndPrecision() throws SQLException {
        final BigDecimal amount = new BigDecimal("123456789012345678.0000100");
        when(delegate.getBoolean(1)).thenReturn(true);
        when(delegate.getByte(2)).thenReturn(Byte.MIN_VALUE);
        when(delegate.getShort(3)).thenReturn(Short.MAX_VALUE);
        when(delegate.getInt(4)).thenReturn(Integer.MIN_VALUE);
        when(delegate.getLong(5)).thenReturn(Long.MAX_VALUE);
        when(delegate.getFloat(6)).thenReturn(1.25f);
        when(delegate.getDouble(7)).thenReturn(Math.nextUp(1.0));
        when(delegate.getBigDecimal(8)).thenReturn(amount);

        assertTrue(proxy.getBoolean(1));
        assertEquals(Byte.MIN_VALUE, proxy.getByte(2));
        assertEquals(Short.MAX_VALUE, proxy.getShort(3));
        assertEquals(Integer.MIN_VALUE, proxy.getInt(4));
        assertEquals(Long.MAX_VALUE, proxy.getLong(5));
        assertEquals(1.25f, proxy.getFloat(6));
        assertEquals(Math.nextUp(1.0), proxy.getDouble(7));
        assertEquals(amount, proxy.getBigDecimal(8));
        verify(delegate, never()).getMetaData();
    }

    @Test
    void typedReadsByIndexBypassObjectConversionAndMetadata() throws SQLException {
        final Date date = Date.valueOf("2024-02-29");
        final Time time = Time.valueOf("12:34:56");
        final Timestamp timestamp = Timestamp.valueOf("2024-02-29 12:34:56.123456789");
        final byte[] bytes = { 1, -1, 0 };
        when(delegate.getDate(1)).thenReturn(date);
        when(delegate.getTime(2)).thenReturn(time);
        when(delegate.getTimestamp(3)).thenReturn(timestamp);
        when(delegate.getBytes(4)).thenReturn(bytes);

        assertSame(date, proxy.getDate(1));
        assertSame(time, proxy.getTime(2));
        assertSame(timestamp, proxy.getTimestamp(3));
        assertSame(bytes, proxy.getBytes(4));
        verify(delegate, never()).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2 })
    void labelResolvedOutsideReportedColumnsSurvivesTheFirstIndexedRead(final int index) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.findColumn("extra")).thenReturn(index);
        when(delegate.getObject(index)).thenReturn("first", "last");
        when(delegate.getObject(1)).thenReturn("ordinary");

        assertEquals("first", proxy.getObject("extra"));
        assertEquals("ordinary", proxy.getObject(1));
        assertEquals("last", proxy.getObject("extra"));
        verify(delegate).findColumn("extra");
    }

    @ParameterizedTest
    @ValueSource(ints = { -1, Integer.MAX_VALUE })
    void invalidColumnCountStillLetsTheDriverRejectAZeroIndex(final int count) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException invalid = new SQLException("invalid column index");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(count);
        when(delegate.getObject(0)).thenThrow(invalid);

        assertSame(invalid, assertThrows(SQLException.class, () -> proxy.getObject(0)));
    }

    @Test
    void unreportedColumnCountLeavesADriverSpecificIndexUntouched() throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final var value = mock(java.sql.Blob.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(-1);
        when(delegate.getObject(0)).thenReturn(value);

        assertSame(value, proxy.getObject(0));
        verify(value, never()).free();
    }

    @Test
    void zeroReportedColumnsDoNotPreventResolvingALabel() throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        when(delegate.getObject(1)).thenReturn("first", "second");
        when(delegate.findColumn("value")).thenReturn(1);

        assertEquals("first", proxy.getObject(1));
        assertEquals("second", proxy.getObject("value"));
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2 })
    void wrapperCloseStillLetsAnOpenDriverHandleIndexesOutsideMetadata(final int index) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.getObject(index)).thenReturn("driver value");
        final ResultSetProxy wrapper = ResultSetProxy.wrap(delegate, false, () -> {
            // The statement still owns the cursor.
        });
        wrapper.close();

        assertTrue(wrapper.isClosed());
        assertEquals("driver value", wrapper.getObject(index));
        verify(delegate, never()).close();
    }

    @Test
    void unsupportedClosedCheckStillDrainsAStreamingCursorOnce() throws SQLException {
        final ResultSetProxy streaming = ResultSetProxy.wrap(delegate, true);
        when(delegate.isClosed()).thenThrow(new SQLFeatureNotSupportedException());
        when(delegate.next()).thenReturn(true, false);

        streaming.close();
        streaming.close();

        assertTrue(streaming.isClosed());
        verify(delegate).isClosed();
        verify(delegate, times(2)).next();
        verify(delegate, never()).close();
    }

    @Test
    void failedClosedCheckDoesNotReadFromABrokenCursorOrRetryOnClose() throws SQLException {
        final ResultSetProxy streaming = ResultSetProxy.wrap(delegate, true);
        final SQLException failure = new SQLException("connection lost", "08006");
        when(delegate.isClosed()).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, streaming::close));
        streaming.close();

        assertTrue(streaming.isClosed());
        verify(delegate).isClosed();
        verify(delegate, never()).next();
        verify(delegate, never()).close();
    }
}
