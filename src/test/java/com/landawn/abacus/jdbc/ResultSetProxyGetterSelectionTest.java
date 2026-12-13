package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("base-test")
class ResultSetProxyGetterSelectionTest {
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "  ", " java.lang.Object ", "java.io.Serializable" })
    void genericClassDoesNotNarrowLaterRowsToDates(final String className) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(className);
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(date, timestamp, "text");

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(date, proxy.getObject(1));
        assertSame(timestamp, proxy.getObject("value"));
        assertEquals("text", proxy.getObject(1));
        verify(delegate, never()).getDate(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void utilDateColumnPreservesTimeAndNanosOnLaterRows(final boolean byLabel) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn("java.util.Date");
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(date, timestamp);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(date, byLabel ? proxy.getObject("value") : proxy.getObject(1));
        assertSame(timestamp, byLabel ? proxy.getObject("value") : proxy.getObject(1));
        verify(delegate, never()).getDate(1);
    }

    @Test
    void paddedTimestampClassPreservesTimeForDirectAndProxyReads() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-01-01 01:02:03.123456789");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(" java.sql.Timestamp ");
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(Date.valueOf("2026-01-01"));
        when(delegate.getTimestamp(1)).thenReturn(timestamp);

        assertSame(timestamp, JdbcUtil.getColumnValue(delegate, 1));
        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(timestamp, proxy.getObject("value"));
        assertSame(timestamp, proxy.getObject(1));
    }

    @Test
    void readingLobsAfterAnotherColumnDoesNotRequireMoreMetadata() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Blob blob = mock(Blob.class);
        final Clob clob = mock(Clob.class);
        final byte[] bytes = { 5, 8 };
        when(delegate.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata already read"));
        when(metadata.getColumnCount()).thenReturn(3);
        when(delegate.getObject(1)).thenReturn("name");
        when(delegate.getObject(2)).thenReturn(blob);
        when(delegate.getObject(3)).thenReturn(clob);
        when(blob.length()).thenReturn(2L);
        when(blob.getBytes(1, 2)).thenReturn(bytes);
        when(clob.length()).thenReturn(3L);
        when(clob.getSubString(1, 3)).thenReturn("abc");

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertEquals("name", proxy.getObject(1));
        assertArrayEquals(bytes, (byte[]) proxy.getObject(2));
        assertEquals("abc", proxy.getObject(3));
        verify(blob).free();
        verify(clob).free();
        verify(delegate).getMetaData();
    }

    @Test
    void labelReadWithoutMetadataDoesNotForceLaterRowsThroughGetDate() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final Date date = Date.valueOf("2025-01-01");
        final Timestamp timestamp = Timestamp.valueOf("2025-01-01 01:23:45.123");
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(date, timestamp, "text");

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(date, proxy.getObject("value"));
        assertSame(timestamp, proxy.getObject("value"));
        assertEquals("text", proxy.getObject("value"));
        verify(delegate, never()).getDate(1);
        verify(delegate).findColumn("value");
    }
}
