package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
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
        for (final String name : new String[] { "columnGetters", "columnGettersByLabel", "metaData" }) {
            final var field = ResultSetProxy.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(proxy), name);
        }
    }
}
