package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;

/**
 * An {@code oracle.sql.TIMESTAMP} of another copy of the Oracle driver (a web application's own ojdbc beside the one visible
 * to this library) cannot be cast to this library's {@code oracle.sql.Datum}. {@code ResultSetProxy.getObject} cast it on
 * every read path and failed with {@code ClassCastException}; it now reads such a value through the driver's
 * {@code getTimestamp}, as {@code JdbcUtil.getColumnValue} does.
 */
class ResultSetProxyOracleDriverCopyTest extends TestBase {

    private static final Timestamp EXPECTED = Timestamp.valueOf("2026-12-15 10:20:30.123456789");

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

    private static Object foreignTimestamp() throws ReflectiveOperationException {
        return foreignTimestampType.getDeclaredConstructor().newInstance();
    }

    private static ResultSet delegateWithColumnClass(final String columnClassName) throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(columnClassName);
        when(delegate.findColumn("created")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(foreignTimestamp());
        when(delegate.getTimestamp(1)).thenReturn(EXPECTED);
        return delegate;
    }

    @Test
    void theTestTypeIsNotTheLibrarysDatum() {
        assertFalse(oracle.sql.Datum.class.isAssignableFrom(foreignTimestampType));
    }

    // Regression: the getter selection cast the value to oracle.sql.Datum.
    @Test
    void getObjectByIndex_timestampColumn_readsTheForeignTimestampThroughTheDriver() throws Exception {
        assertEquals(EXPECTED, ResultSetProxy.wrap(delegateWithColumnClass("oracle.sql.TIMESTAMP")).getObject(1));
    }

    @Test
    void getObjectByLabel_timestampColumn_readsTheForeignTimestampThroughTheDriver() throws Exception {
        assertEquals(EXPECTED, ResultSetProxy.wrap(delegateWithColumnClass("oracle.sql.TIMESTAMP")).getObject("created"));
    }

    // A generic column keeps reading each value with getObject and converted every later Oracle timestamp by the same cast.
    @Test
    void getObject_genericColumn_readsEveryForeignTimestampThroughTheDriver() throws Exception {
        final ResultSet delegate = delegateWithColumnClass("java.lang.Object");
        when(delegate.getObject(1)).thenReturn("first", foreignTimestamp(), foreignTimestamp());
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertEquals("first", proxy.getObject(1));
        assertEquals(EXPECTED, proxy.getObject(1));
        assertEquals(EXPECTED, proxy.getObject("created"));
    }

    // Without metadata the value was cast the same way.
    @Test
    void getObject_nullMetadata_readsTheForeignTimestampThroughTheDriver() throws SQLException, ReflectiveOperationException {
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getMetaData()).thenReturn(null);
        when(delegate.findColumn("created")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(foreignTimestamp());
        when(delegate.getTimestamp(1)).thenReturn(EXPECTED);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertEquals(EXPECTED, proxy.getObject(1));
        assertEquals(EXPECTED, proxy.getObject("created"));
    }
}
