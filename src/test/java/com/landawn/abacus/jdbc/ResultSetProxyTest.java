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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class ResultSetProxyTest extends ResultSetProxyTestSupport {

    @Test
    void streamingCloseReadsToEndOnceAndLeavesDelegateOpen() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.next()).thenReturn(true, true, false);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, true);

        assertFalse(proxy.isClosed());
        proxy.close();
        proxy.close();

        // Connector/J fails to close a streamed result while the next one streams; the statement releases it.
        verify(delegate, Mockito.times(3)).next();
        verify(delegate, Mockito.never()).close();
        assertTrue(proxy.isClosed());
    }

    @Test
    void streamingClosePropagatesReadFailureWithoutClosingDelegate() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final SQLException readFailure = new SQLException("read failed");
        when(delegate.next()).thenThrow(readFailure);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, true);

        assertSame(readFailure, assertThrows(SQLException.class, proxy::close));
        proxy.close();

        verify(delegate).next();
        verify(delegate, Mockito.never()).close();
        assertTrue(proxy.isClosed());
    }

    @Test
    void streamingCloseDoesNotReadAnAlreadyClosedDelegate() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.isClosed()).thenReturn(true);

        ResultSetProxy.wrap(delegate, true).close();

        verify(delegate, Mockito.never()).next();
        verify(delegate, Mockito.never()).close();
    }

    @Test
    void testWrap_UnwrapsImplementedInterfaceToProxy() throws SQLException {
        ResultSet delegate = Mockito.mock(ResultSet.class);

        ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertSame(proxy, proxy.unwrap(ResultSet.class));
    }

    @Test
    void testDelegatesRowAccessMethods() throws SQLException {
        ResultSet delegate = Mockito.mock(ResultSet.class);
        when(delegate.next()).thenReturn(true);
        when(delegate.getString(1)).thenReturn("value");

        ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertTrue(proxy.next());
        assertEquals("value", proxy.getString(1));
        verify(delegate).next();
        verify(delegate).getString(1);
    }

    @Test
    void testCloseAndWrapperChecksProxyFirst() throws SQLException {
        ResultSet delegate = Mockito.mock(ResultSet.class);

        ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertTrue(proxy.isWrapperFor(ResultSet.class));
        proxy.close();

        verify(delegate).close();
    }

    @Test
    void wrapperChecks_unknownAndNullTypes_onlyUnwrapDelegatesNull() throws SQLException {
        final SQLException invalid = new SQLException("missing interface");
        when(delegate.unwrap(null)).thenThrow(invalid);

        assertFalse(proxy.isWrapperFor(null));
        assertFalse(proxy.isWrapperFor(Statement.class));
        assertSame(invalid, assertThrows(SQLException.class, () -> proxy.unwrap(null)));
        verify(delegate, Mockito.never()).isWrapperFor(null);
        verify(delegate).isWrapperFor(Statement.class);
    }

    @Test
    void testWrapperChecksDelegateForVendorInterface() throws SQLException {
        final ResultSet delegate = Mockito.mock(ResultSet.class);
        final VendorResultSet vendorResultSet = Mockito.mock(VendorResultSet.class);
        when(delegate.isWrapperFor(VendorResultSet.class)).thenReturn(true);
        when(delegate.unwrap(VendorResultSet.class)).thenReturn(vendorResultSet);

        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate);

        assertTrue(proxy.isWrapperFor(VendorResultSet.class));
        assertSame(vendorResultSet, proxy.unwrap(VendorResultSet.class));
        verify(delegate).isWrapperFor(VendorResultSet.class);
        verify(delegate).unwrap(VendorResultSet.class);
    }

    @Test
    void testGetMetaData() throws SQLException {
        ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(meta);
        assertSame(meta, proxy.getMetaData());
    }

    @Test
    void testGetStatement() throws SQLException {
        Statement stmt = Mockito.mock(Statement.class);
        when(delegate.getStatement()).thenReturn(stmt);
        assertSame(stmt, proxy.getStatement());
    }

    @Test
    void testIsClosed() throws SQLException {
        when(delegate.isClosed()).thenReturn(false);
        assertFalse(proxy.isClosed());
    }

    @Test
    void testGetWarnings() throws SQLException {
        assertNull(proxy.getWarnings());
    }

    @Test
    void testClearWarnings() throws SQLException {
        proxy.clearWarnings();
        verify(delegate).clearWarnings();
    }

    @Test
    void proxyConstructorRejectsNullWhileTheFactoryStillAcceptsIt() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new ResultSetProxy(null));

        assertTrue(failure.getMessage().contains("delegate"));
        assertNull(ResultSetProxy.wrap(null));
        assertNull(ResultSetProxy.wrap(null, true));
    }

    @Test
    void wrapIsIdempotentWhenReadToEndOnCloseMatches() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy standardProxy = ResultSetProxy.wrap(raw);
        assertSame(standardProxy, ResultSetProxy.wrap(standardProxy));
        assertSame(standardProxy, ResultSetProxy.wrap(standardProxy, false));

        final ResultSetProxy streamingProxy = ResultSetProxy.wrap(raw, true);
        assertSame(streamingProxy, ResultSetProxy.wrap(streamingProxy, true));

        final ResultSetProxy upgradedToStreaming = ResultSetProxy.wrap(standardProxy, true);
        org.junit.jupiter.api.Assertions.assertNotSame(standardProxy, upgradedToStreaming);
        when(raw.next()).thenReturn(true, false);
        upgradedToStreaming.close();
        verify(raw, Mockito.times(2)).next();
        verify(raw, Mockito.never()).close();
    }

    @Test
    void sharesCachedColumnGetterBetweenIndexAndLabelAccess() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(raw.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(raw.findColumn("col")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("row1", "row2");

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertEquals("row1", wrapped.getObject(1));
        assertEquals("row2", wrapped.getObject("col"));

        verify(raw, Mockito.times(1)).getMetaData();
        verify(raw, Mockito.times(1)).findColumn("col");
    }

    // Reverse direction: an index read of SQL NULL sizes the index cache without caching a getter; the label read that
    // resolves the getter (here a DATE value whose metadata says TIMESTAMP) fills the index cache, so the next index read
    // uses that getter directly, without another metadata lookup or a getObject call.
    @Test
    void labelResolvedGetterIsReusedByLaterIndexAccess() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        final java.sql.Timestamp ts1 = new java.sql.Timestamp(1_000L);
        final java.sql.Timestamp ts2 = new java.sql.Timestamp(2_000L);
        when(raw.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(raw.findColumn("col")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(null, new java.sql.Date(1_000L));
        when(raw.getTimestamp(1)).thenReturn(ts1, ts2);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertNull(wrapped.getObject(1));
        verify(raw, Mockito.times(1)).getMetaData();

        assertSame(ts1, wrapped.getObject("col"));
        verify(raw, Mockito.times(1)).getMetaData();

        assertSame(ts2, wrapped.getObject(1));

        verify(raw, Mockito.times(1)).getMetaData();
        verify(raw, Mockito.times(2)).getObject(1);
        verify(raw, Mockito.times(2)).getTimestamp(1);
        verify(raw, Mockito.times(1)).findColumn("col");
    }

    @Test
    void wrapStreamingRejectsNullArguments() {
        final ResultSet raw = mock(ResultSet.class);
        assertThrows(IllegalArgumentException.class, () -> ResultSetProxy.wrapStreaming(null, proxy -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> ResultSetProxy.wrapStreaming(raw, null));
    }

    @Test
    void threeArgWrapWithNullCloseHandlerReusesExistingProxy() {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy first = ResultSetProxy.wrap(raw, false);
        assertSame(first, ResultSetProxy.wrap(first, false, null));
        assertNotSame(first, ResultSetProxy.wrap(first, true, null));

        final ResultSetProxy readToEnd = ResultSetProxy.wrap(raw, true);
        assertSame(readToEnd, ResultSetProxy.wrap(readToEnd, true, null));
        assertNotSame(readToEnd, ResultSetProxy.wrap(readToEnd, false, null));
        assertNull(ResultSetProxy.wrap(null, true, null));
    }

    @Test
    void cachedMetaDataIsReusedAcrossColumnsAndClearedOnClose() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        final java.sql.Timestamp ts1 = new java.sql.Timestamp(1_000L);
        final java.sql.Timestamp ts2 = new java.sql.Timestamp(2_000L);
        when(raw.getMetaData()).thenReturn(meta);
        when(raw.isClosed()).thenReturn(false);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(meta.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(raw.getObject(1)).thenReturn(new java.sql.Date(1_000L));
        when(raw.getObject(2)).thenReturn(new java.sql.Date(2_000L));
        when(raw.getTimestamp(1)).thenReturn(ts1);
        when(raw.getTimestamp(2)).thenReturn(ts2);

        final Field metaDataField = ResultSetProxy.class.getDeclaredField("metaData");
        metaDataField.setAccessible(true);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertSame(ts1, wrapped.getObject(1));
        assertSame(ts2, wrapped.getObject(2));
        verify(raw, Mockito.times(1)).getMetaData();
        assertSame(meta, metaDataField.get(wrapped));

        wrapped.close();
        verify(raw, Mockito.times(1)).close();
        assertNull(metaDataField.get(wrapped), "close() must clear cached metaData");
        // Plain proxy keeps isClosed() delegating to raw.isClosed() because closeCalled is tracked separately.
        assertFalse(wrapped.isClosed());

        // After close(), calling getMetaData() or getObject(1) on a plain proxy delegates without re-caching metaData.
        assertSame(meta, wrapped.getMetaData());
        verify(raw, Mockito.times(2)).getMetaData();
        assertNull(metaDataField.get(wrapped), "post-close getMetaData() must not re-cache metaData");

        // One snapshot serves the column count and temporal conversion within the same read.
        // A later read must still ask the driver again because this wrapper has been closed.
        assertSame(ts1, wrapped.getObject(1));
        verify(raw, Mockito.times(3)).getMetaData();
        assertSame(ts2, wrapped.getObject(2));
        verify(raw, Mockito.times(4)).getMetaData();
        assertNull(metaDataField.get(wrapped), "post-close getObject must not re-cache metaData");
    }

    @Test
    void getMetaDataPrimesCacheBeforeIndexAndLabelGetObjectCalls() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(raw.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnClassName(1)).thenReturn("java.lang.String");
        when(raw.findColumn("col")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("first", "second");

        final Field metaDataField = ResultSetProxy.class.getDeclaredField("metaData");
        metaDataField.setAccessible(true);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertSame(meta, wrapped.getMetaData());
        assertSame(meta, metaDataField.get(wrapped));

        assertEquals("first", wrapped.getObject(1));
        assertEquals("second", wrapped.getObject("col"));
        // Primed by getMetaData(), so getObject(1) and getObject("col") trigger zero extra delegate.getMetaData() calls.
        verify(raw, Mockito.times(1)).getMetaData();
    }

    @Test
    void closedStreamingAndCloseHandlerWrappersDoNotRecacheMetaData() throws Exception {
        final Field metaDataField = ResultSetProxy.class.getDeclaredField("metaData");
        metaDataField.setAccessible(true);

        for (final boolean useCloseHandler : new boolean[] { false, true }) {
            final ResultSet raw = mock(ResultSet.class);
            final ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(raw.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(1);
            when(raw.getObject(1)).thenReturn("val");
            when(raw.next()).thenReturn(false);

            final ResultSetProxy wrapped = useCloseHandler ? ResultSetProxy.wrap(raw, false, () -> {
            }) : ResultSetProxy.wrap(raw, true);

            assertEquals("val", wrapped.getObject(1));
            assertNotNull(metaDataField.get(wrapped));

            wrapped.close();
            assertTrue(wrapped.isClosed());
            assertNull(metaDataField.get(wrapped));

            assertSame(meta, wrapped.getMetaData());
            assertNull(metaDataField.get(wrapped), "post-close getMetaData() must not re-cache on wrapper");

            assertEquals("val", wrapped.getObject(1));
            assertNull(metaDataField.get(wrapped), "post-close getObject(1) must not re-cache on wrapper");
            verify(raw, Mockito.times(3)).getMetaData();
        }
    }

    @Test
    void threeArgWrapWithNullCloseHandlerDoesNotReuseCloseHandlerProxy() {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy handlerProxy = ResultSetProxy.wrap(raw, false, () -> {
        });

        assertNotSame(handlerProxy, ResultSetProxy.wrap(handlerProxy, false, null));
        assertNotSame(handlerProxy, ResultSetProxy.wrap(handlerProxy, true, null));
    }

    private interface VendorResultSet extends ResultSet {
        // Test-only vendor extension.
    }
}
