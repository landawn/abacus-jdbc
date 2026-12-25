package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
class ResultSetProxyCacheLifecycleTest {
    @ParameterizedTest
    @ValueSource(classes = { Date.class, Timestamp.class })
    void aDateFirstDoesNotForceTemporalReadsThroughAnAliasOrIndex(final Class<?> declared) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-10-11");
        final Timestamp time = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(declared.getName());
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.findColumn("VALUE")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(date, "alias", "index", "original", date);
        when(delegate.getTimestamp(1)).thenReturn(time);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame(declared == Date.class ? date : time, proxy.getObject("value"));
        assertEquals("alias", proxy.getObject("VALUE"));
        assertEquals("index", proxy.getObject(1));
        assertEquals("original", proxy.getObject("value"));
        assertSame(declared == Date.class ? date : time, proxy.getObject(1));
        verify(metadata).getColumnClassName(1);
        verify(delegate, never()).getDate(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void labelFirstMixedColumnKeepsItsGenericGetterAcrossIndexesAndAliases(final boolean useIndex) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.findColumn("VALUE")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn("first", Date.valueOf("2026-10-11"), "last", Date.valueOf("2026-10-11"));
        when(delegate.getTimestamp(1)).thenReturn(timestamp);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertEquals("first", proxy.getObject("value"));
        verify(delegate, never()).getMetaData();
        assertSame(timestamp, useIndex ? proxy.getObject(1) : proxy.getObject("VALUE"));
        assertEquals("last", useIndex ? proxy.getObject(1) : proxy.getObject("VALUE"));
        assertSame(timestamp, proxy.getObject("value"));
        verify(metadata).getColumnClassName(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void getObject_dateAfterTextInGenericColumn_reusesMetadataAndPreservesOtherTypes(final boolean byLabel) throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-10-11");
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(delegate.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata requested twice"));
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Object.class.getName());
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn("text", date, timestamp);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertSame("text", proxy.getObject(1));
        assertSame(date, byLabel ? proxy.getObject("value") : proxy.getObject(1));
        assertSame(timestamp, proxy.getObject(1));
        verify(delegate).getMetaData();
    }

    @Test
    void mixedOracleTimestampsAfterTextKeepTheGenericGetter() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp plain = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        final Timestamp zoned = Timestamp.valueOf("2026-10-11 02:34:56");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.findColumn("value")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn("first", new oracle.sql.TIMESTAMP(plain), new oracle.sql.TIMESTAMPLTZ(), "last");
        when(delegate.getTimestamp(1)).thenReturn(zoned);

        final ResultSet proxy = ResultSetProxy.wrap(delegate);
        assertEquals("first", proxy.getObject(1));
        assertEquals(plain, proxy.getObject(1));
        assertSame(zoned, proxy.getObject("value"));
        assertEquals("last", proxy.getObject("value"));
        verify(metadata, never()).getColumnClassName(1);
        verify(delegate).getTimestamp(1);
    }

    @Test
    void aDateReadUsesOneMetadataSnapshotEvenWhenTheWrapperIsClosed() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56");
        when(delegate.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata requested twice"));
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(delegate.getObject(1)).thenReturn(Date.valueOf("2026-10-11"));
        when(delegate.getTimestamp(1)).thenReturn(timestamp);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
        });
        proxy.close();

        assertSame(timestamp, proxy.getObject(1));
        verify(delegate).getMetaData();
        assertCachesReleased(proxy);
    }

    @Test
    void closeDuringColumnLookupDoesNotRecreateTheCacheOrLoseTheDriverValue() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
        });
        final Object value = new Object();
        when(delegate.findColumn("value")).thenAnswer(invocation -> {
            proxy.close();
            return 1;
        });
        when(delegate.getObject(1)).thenReturn(value);

        assertSame(value, proxy.getObject("value"));
        assertCachesReleased(proxy);
    }

    @Test
    void readsAfterClosingTheWrapperStillConvertValuesWithoutRetainingLookups() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp time = Timestamp.valueOf("2026-10-11 12:34:56.000000001");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(delegate.getObject(1)).thenReturn(Date.valueOf("2026-10-11"));
        when(delegate.getTimestamp(1)).thenReturn(time);
        when(delegate.findColumn("created")).thenReturn(1);

        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
            // The statement owns the cursor and leaves it open.
        });
        assertSame(time, proxy.getObject(1));
        assertSame(time, proxy.getObject("created"));
        proxy.close();

        assertSame(time, proxy.getObject(1));
        assertSame(time, proxy.getObject("created"));
        assertCachesReleased(proxy);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void driverErrorsAfterCloseDoNotRecreateLookupCaches(final int index) throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException closed = new SQLException("cursor closed");
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.getObject(index)).thenThrow(closed);
        when(delegate.findColumn("created")).thenThrow(closed);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate);
        proxy.close();

        assertSame(closed, assertThrows(SQLException.class, () -> proxy.getObject(index)));
        assertSame(closed, assertThrows(SQLException.class, () -> proxy.getObject("created")));
        assertCachesReleased(proxy);
    }

    private static void assertCachesReleased(final ResultSetProxy proxy) throws ReflectiveOperationException {
        for (final String name : new String[] { "columnGetters", "columnGettersByLabel", "resolvedColumns", "metaData" }) {
            final var field = ResultSetProxy.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(proxy), name);
        }
    }
}
