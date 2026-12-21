package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class ResultSetProxyD5FixesTest extends TestBase {

    @ParameterizedTest
    @ValueSource(ints = { -1, -2, Integer.MAX_VALUE })
    void f114_invalidColumnCountDoesNotCrashIndexOrLabelReads(final int columnCount) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Blob blob = mock(Blob.class);
        final Timestamp ts = Timestamp.valueOf("2026-10-11 12:34:56.0");
        final byte[] payload = { 1, 2, 3 };

        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(columnCount);
        when(delegate.findColumn("col")).thenReturn(1);
        when(blob.length()).thenReturn(3L);
        when(blob.getBytes(1, 3)).thenReturn(payload);
        when(delegate.getObject(1)).thenReturn(blob, new oracle.sql.TIMESTAMP(ts));
        when(metadata.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(delegate.getTimestamp(1)).thenReturn(ts);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertArrayEquals(payload, (byte[]) proxy.getObject(1));
        assertEquals(ts, proxy.getObject("col"));
        verify(blob).free();
    }

    @Test
    void f115_drainStreamingRowsRespectsExhaustedInnerStreamingProxy() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final AtomicInteger nextCalls = new AtomicInteger();
        when(raw.next()).thenAnswer(inv -> {
            final int call = nextCalls.incrementAndGet();
            if (call == 1) {
                return true;
            }
            if (call == 2) {
                return false;
            }
            throw new SQLException("next() called after EOF");
        });

        final ResultSetProxy inner = ResultSetProxy.wrapStreaming(raw, p -> {
        });
        assertEquals(true, inner.next());
        assertEquals(false, inner.next());

        final ResultSetProxy outer = ResultSetProxy.wrap(inner, true);
        outer.close();
        assertEquals(2, nextCalls.get());
    }

    @Test
    void f115_drainStreamingRowsPropagatesReachedEndToInnerProxy() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final AtomicInteger nextCalls = new AtomicInteger();
        when(raw.next()).thenAnswer(inv -> {
            final int call = nextCalls.incrementAndGet();
            if (call == 1) {
                return true;
            }
            if (call == 2) {
                return false;
            }
            throw new SQLException("next() called after EOF");
        });

        final ResultSetProxy inner = ResultSetProxy.wrap(raw, false);
        final ResultSetProxy outer = ResultSetProxy.wrap(inner, true);
        outer.close();
        assertEquals(2, nextCalls.get());

        // Calling drainStreamingRows() directly on inner must not advance raw again.
        inner.drainStreamingRows();
        assertEquals(2, nextCalls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = { "java.lang.Object", "java.util.Date" })
    void f116_genericColumnQueriesColumnClassNameOnlyOnceForMultipleDates(final String declaredType) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date d1 = Date.valueOf("2026-01-01");
        final Date d2 = Date.valueOf("2026-01-02");
        final Timestamp ts = Timestamp.valueOf("2026-01-03 04:05:06.123");

        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(declaredType);
        when(delegate.getObject(1)).thenReturn(d1, d2, new oracle.sql.DATE(), ts, "text");
        when(delegate.getDate(1)).thenReturn(d2);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(d1, proxy.getObject(1));
        assertSame(d2, proxy.getObject(1));
        assertSame(d2, proxy.getObject(1));
        assertSame(ts, proxy.getObject(1));
        assertEquals("text", proxy.getObject(1));

        verify(metadata, times(1)).getColumnClassName(1);
        verify(delegate, never()).getTimestamp(1);
        verify(delegate, times(1)).getDate(1);
    }

    @Test
    void f116_timestampColumnAfterTextCachesGenericTimestampSentinel() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date d1 = Date.valueOf("2026-02-01");
        final Date d2 = Date.valueOf("2026-02-02");
        final Timestamp ts1 = Timestamp.valueOf("2026-02-01 10:20:30.0");
        final Timestamp ts2 = Timestamp.valueOf("2026-02-02 11:22:33.0");

        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(delegate.getObject(1)).thenReturn("first", d1, d2, "last");
        when(delegate.getTimestamp(1)).thenReturn(ts1, ts2);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertEquals("first", proxy.getObject(1));
        assertSame(ts1, proxy.getObject(1));
        assertSame(ts2, proxy.getObject(1));
        assertEquals("last", proxy.getObject(1));

        verify(metadata, times(1)).getColumnClassName(1);
        verify(delegate, times(2)).getTimestamp(1);
    }

    @ParameterizedTest
    @ValueSource(strings = { "oracle.sql.TIMESTAMPTZ", "oracle.sql.TIMESTAMPLTZ" })
    void f118_zonedOracleTimestampColumnReadsDateViaGetTimestampAndCaches(final String declaredType) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp ts1 = Timestamp.valueOf("2026-03-01 08:00:00.0");
        final Timestamp ts2 = Timestamp.valueOf("2026-03-02 09:00:00.0");

        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(declaredType);
        when(delegate.getObject(1)).thenReturn(Date.valueOf("2026-03-01"));
        when(delegate.getTimestamp(1)).thenReturn(ts1, ts2);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(ts1, proxy.getObject(1));
        assertSame(ts2, proxy.getObject(1));

        verify(metadata, times(1)).getColumnClassName(1);
        verify(delegate, times(1)).getObject(1);
        verify(delegate, times(2)).getTimestamp(1);
    }

    @Test
    void f117_nullMetadataMaterializesBlobAndClobAndConvertsOracleDate() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        final Clob clob = mock(Clob.class);
        final Timestamp ts = Timestamp.valueOf("2026-04-01 05:06:07.0");
        when(delegate.getMetaData()).thenReturn(null);
        when(blob.length()).thenReturn(2L);
        when(blob.getBytes(1, 2)).thenReturn(new byte[] { 9, 8 });
        when(clob.length()).thenReturn(2L);
        when(clob.getSubString(1, 2)).thenReturn("ok");
        when(delegate.getObject(1)).thenReturn(blob, clob, new oracle.sql.DATE());
        when(delegate.getTimestamp(1)).thenReturn(ts);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertArrayEquals(new byte[] { 9, 8 }, (byte[]) proxy.getObject(1));
        assertEquals("ok", proxy.getObject(1));
        assertSame(ts, proxy.getObject(1));
        verify(blob).free();
        verify(clob).free();
        assertThrows(SQLException.class, () -> {
            when(delegate.getObject(2)).thenThrow(new SQLException("boom"));
            proxy.getObject(2);
        });
    }
}
