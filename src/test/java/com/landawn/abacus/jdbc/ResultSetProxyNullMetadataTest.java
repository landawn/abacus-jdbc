package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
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

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * {@code ResultSetProxy.getObject(int)} tolerates a driver whose {@code getMetaData()} returns {@code null} (a JDBC
 * violation), as {@code getObject(String)} and the date/timestamp checks do: the value is read from the wrapped result
 * set. It failed every read with a {@code NullPointerException}.
 */
class ResultSetProxyNullMetadataTest extends TestBase {

    // BUG FIX: the first getObject(int) dereferenced the null metadata for the column count.
    @Test
    void getObjectByIndexReadsFromTheDelegateWhenMetadataIsNull() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final Date date = Date.valueOf("2026-01-02");
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.getObject(1)).thenReturn("text", (Object) null);
        when(delegate.getObject(2)).thenReturn(date);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);

        assertEquals("text", proxy.getObject(1));
        assertNull(proxy.getObject(1));
        assertSame(date, proxy.getObject(2));
        // No getter strategy is cached without a column count: every read goes to the delegate.
        assertSame(date, proxy.getObject(2));
        verify(delegate, times(2)).getObject(1);
        verify(delegate, times(2)).getObject(2);
    }

    // An invalid index is still the driver's failure.
    @Test
    void getObjectByIndexKeepsTheDriverFailureWhenMetadataIsNull() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final SQLException invalidIndex = new SQLException("invalid column index");
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.getObject(9)).thenThrow(invalidIndex);

        assertSame(invalidIndex, assertThrows(SQLException.class, () -> ResultSetProxy.wrap(delegate).getObject(9)));
    }

    // The label form already tolerated null metadata; both forms keep working on the same proxy.
    @Test
    void getObjectByLabelAndIndexBothWorkWhenMetadataIsNull() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final Date date = Date.valueOf("2026-01-02");
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.findColumn("d")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(date);
        when(delegate.getDate(1)).thenReturn(date);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);

        assertEquals(date, proxy.getObject("d"));
        assertEquals(date, proxy.getObject(1));
        assertEquals(date, proxy.getObject("d"));
    }

    // BUG FIX: the null-metadata fallback of getObject(int) returned the driver's Blob/Clob (never freed), while
    // getObject(String) of the same column returned byte[]/String.
    @Test
    void getObjectByIndexMaterializesLobsLikeTheLabelFormWhenMetadataIsNull() throws SQLException {
        final byte[] bytes = { 1, 2, 3 };
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.findColumn("b")).thenReturn(1);
        when(delegate.findColumn("c")).thenReturn(2);

        final java.util.List<Blob> blobs = new java.util.ArrayList<>();
        final java.util.List<Clob> clobs = new java.util.ArrayList<>();
        when(delegate.getObject(1)).thenAnswer(inv -> {
            final Blob blob = mock(Blob.class);
            when(blob.length()).thenReturn(3L);
            when(blob.getBytes(1, 3)).thenReturn(bytes);
            blobs.add(blob);
            return blob;
        });
        when(delegate.getObject(2)).thenAnswer(inv -> {
            final Clob clob = mock(Clob.class);
            when(clob.length()).thenReturn(4L);
            when(clob.getSubString(1, 4)).thenReturn("text");
            clobs.add(clob);
            return clob;
        });

        // Index first, on a fresh proxy: nothing is cached yet.
        final ResultSet proxy = ResultSetProxy.wrap(delegate);

        assertArrayEquals(bytes, (byte[]) proxy.getObject(1));
        assertEquals("text", proxy.getObject(2));
        // Later rows too (no getter strategy is cached without a column count).
        assertArrayEquals(bytes, (byte[]) proxy.getObject(1));
        assertEquals("text", proxy.getObject(2));
        // The same as the label form returns.
        assertArrayEquals(bytes, (byte[]) proxy.getObject("b"));
        assertEquals("text", proxy.getObject("c"));
        assertArrayEquals(bytes, (byte[]) proxy.getObject(1));
        assertEquals("text", proxy.getObject(2));

        assertEquals(4, blobs.size());
        assertEquals(4, clobs.size());

        for (final Blob blob : blobs) {
            verify(blob).free();
        }

        for (final Clob clob : clobs) {
            verify(clob).free();
        }
    }

    // A LOB that fails to materialize is still freed, and the failure is the caller's.
    @Test
    void getObjectByIndexFreesALobThatFailsToMaterializeWhenMetadataIsNull() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        final SQLException readFailure = new SQLException("lob read");
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.getObject(1)).thenReturn(blob);
        when(blob.length()).thenThrow(readFailure);

        assertSame(readFailure, assertThrows(SQLException.class, () -> ResultSetProxy.wrap(delegate).getObject(1)));
        verify(blob).free();
    }

    // A driver that reports metadata from a later call on is served normally from then on.
    @Test
    void getObjectByIndexUsesMetadataOnceTheDriverReportsIt() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(null, metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.getObject(1)).thenReturn("a", "b", "c");

        final ResultSet proxy = ResultSetProxy.wrap(delegate);

        assertEquals("a", proxy.getObject(1));
        assertEquals("b", proxy.getObject(1));
        assertEquals("c", proxy.getObject(1));
        verify(metadata).getColumnCount();
    }

    @Test
    void getObject_oracleDateAfterTextWithoutMetadata_preservesTimeByLabel() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 08:09:10");
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn("text", new oracle.sql.DATE(timestamp), "tail");
        when(delegate.getTimestamp(1)).thenReturn(timestamp);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertEquals("text", proxy.getObject("value"));
        assertSame(timestamp, proxy.getObject("value"));
        assertEquals("tail", proxy.getObject("value"));
        verify(delegate).findColumn("value");
    }

    // BUG FIX: without metadata an oracle.sql.TIMESTAMP/TIMESTAMPTZ/TIMESTAMPLTZ/DATE value was returned raw by label and by
    // index. 4.10.0 converted Oracle timestamps by label; the conversion needs no metadata, so it applies to both forms.
    @Test
    void oracleTemporalValuesAreConvertedWithoutMetadataByLabelAndIndex() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 12:34:56.123456789");
        final Timestamp zoned = Timestamp.valueOf("2026-10-15 01:02:03");
        final Timestamp date = Timestamp.valueOf("2026-10-15 08:09:10");
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.findColumn("ts")).thenReturn(1);
        when(delegate.findColumn("tz")).thenReturn(2);
        when(delegate.findColumn("ltz")).thenReturn(3);
        when(delegate.findColumn("d")).thenReturn(4);
        when(delegate.getObject(1)).thenAnswer(inv -> new oracle.sql.TIMESTAMP(timestamp));
        when(delegate.getObject(2)).thenAnswer(inv -> new oracle.sql.TIMESTAMPTZ());
        when(delegate.getObject(3)).thenAnswer(inv -> new oracle.sql.TIMESTAMPLTZ());
        when(delegate.getObject(4)).thenAnswer(inv -> new oracle.sql.DATE(date));
        when(delegate.getTimestamp(2)).thenReturn(zoned);
        when(delegate.getTimestamp(3)).thenReturn(zoned);
        when(delegate.getTimestamp(4)).thenReturn(date);

        final ResultSet byLabel = ResultSetProxy.wrap(delegate);
        assertEquals(timestamp, byLabel.getObject("ts"));
        assertSame(zoned, byLabel.getObject("tz"));
        assertSame(zoned, byLabel.getObject("ltz"));
        // An Oracle DATE carries a time of day, so it is not truncated to a java.sql.Date.
        assertSame(date, byLabel.getObject("d"));

        final ResultSet byIndex = ResultSetProxy.wrap(delegate);
        assertEquals(timestamp, byIndex.getObject(1));
        assertSame(zoned, byIndex.getObject(2));
        assertSame(zoned, byIndex.getObject(3));
        assertSame(date, byIndex.getObject(4));
        // Later rows are converted again: no getter is cached without metadata.
        assertEquals(timestamp, byIndex.getObject(1));
        assertEquals(timestamp, byLabel.getObject("ts"));
    }

    // A date is the only value whose conversion depends on the metadata. The driver has just reported that there is none.
    @Test
    void aDateAsksTheDriverForItsMetadataOncePerRead() throws SQLException {
        final Date date = Date.valueOf("2026-01-02");
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getMetaData()).thenReturn(null).thenThrow(new SQLException("second lookup"));
        when(delegate.getObject(1)).thenReturn(date);
        assertSame(date, ResultSetProxy.wrap(delegate).getObject(1));
        verify(delegate, times(1)).getMetaData();

        final Timestamp withTime = Timestamp.valueOf("2026-10-15 08:09:10");
        final ResultSet oracleRow = mock(ResultSet.class);
        when(oracleRow.getMetaData()).thenReturn(null).thenThrow(new SQLException("second lookup"));
        when(oracleRow.getObject(1)).thenReturn(new oracle.sql.DATE(withTime));
        when(oracleRow.getTimestamp(1)).thenReturn(withTime);
        assertSame(withTime, ResultSetProxy.wrap(oracleRow).getObject(1));
        verify(oracleRow, times(1)).getMetaData();

        final ResultSet byLabel = mock(ResultSet.class);
        when(byLabel.getMetaData()).thenReturn(null).thenThrow(new SQLException("second lookup"));
        when(byLabel.findColumn("d")).thenReturn(1);
        when(byLabel.getObject(1)).thenReturn(date);
        assertSame(date, ResultSetProxy.wrap(byLabel).getObject("d"));
        verify(byLabel, times(1)).getMetaData();
    }

    // The next read asks again, so a driver that reports the metadata later on is still served from then on.
    @Test
    void everyReadOfADateAsksForMissingMetadataAgain() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 08:09:10");
        final Date date = Date.valueOf("2026-10-15");
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getMetaData()).thenReturn(null, null, metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(delegate.getObject(1)).thenReturn(date);
        when(delegate.getTimestamp(1)).thenReturn(timestamp);
        final ResultSet proxy = ResultSetProxy.wrap(delegate);

        assertSame(date, proxy.getObject(1));
        assertSame(date, proxy.getObject(1));
        assertSame(timestamp, proxy.getObject(1));
        verify(delegate, times(3)).getMetaData();
    }
}
