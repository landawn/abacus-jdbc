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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

class ResultSetProxyTest extends ResultSetProxyTestSupport {

    // -------------------------------------------------------------------------
    // Construction & wrap / wrapStreaming factory methods
    // -------------------------------------------------------------------------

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
        assertNotSame(standardProxy, upgradedToStreaming);
        when(raw.next()).thenReturn(true, false);
        upgradedToStreaming.close();
        verify(raw, times(2)).next();
        verify(raw, never()).close();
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
    void threeArgWrapWithNullCloseHandlerDoesNotReuseCloseHandlerProxy() {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy handlerProxy = ResultSetProxy.wrap(raw, false, () -> {
        });

        assertNotSame(handlerProxy, ResultSetProxy.wrap(handlerProxy, false, null));
        assertNotSame(handlerProxy, ResultSetProxy.wrap(handlerProxy, true, null));
    }

    @Test
    void wrapStreamingRejectsNullArguments() {
        final ResultSet raw = mock(ResultSet.class);
        final IllegalArgumentException nullRs = assertThrows(IllegalArgumentException.class, () -> ResultSetProxy.wrapStreaming(null, p -> {
        }));
        assertEquals("'rs' cannot be null", nullRs.getMessage());

        final IllegalArgumentException nullBoth = assertThrows(IllegalArgumentException.class, () -> ResultSetProxy.wrapStreaming(null, null));
        assertEquals("'rs' cannot be null", nullBoth.getMessage());

        assertThrows(IllegalArgumentException.class, () -> ResultSetProxy.wrapStreaming(raw, null));
    }

    // -------------------------------------------------------------------------
    // Wrapper interface (unwrap / isWrapperFor) & basic delegation
    // -------------------------------------------------------------------------

    @Test
    void testWrap_UnwrapsImplementedInterfaceToProxy() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertSame(wrapped, wrapped.unwrap(ResultSet.class));
    }

    @Test
    void testDelegatesRowAccessMethods() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        when(raw.next()).thenReturn(true);
        when(raw.getString(1)).thenReturn("value");

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertTrue(wrapped.next());
        assertEquals("value", wrapped.getString(1));
        verify(raw).next();
        verify(raw).getString(1);
    }

    @Test
    void testCloseAndWrapperChecksProxyFirst() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertTrue(wrapped.isWrapperFor(ResultSet.class));
        wrapped.close();

        verify(raw).close();
    }

    @Test
    void wrapperChecks_unknownAndNullTypes_onlyUnwrapDelegatesNull() throws SQLException {
        final SQLException invalid = new SQLException("missing interface");
        when(delegate.unwrap(null)).thenThrow(invalid);

        assertFalse(proxy.isWrapperFor(null));
        assertFalse(proxy.isWrapperFor(Statement.class));
        assertSame(invalid, assertThrows(SQLException.class, () -> proxy.unwrap(null)));
        verify(delegate, never()).isWrapperFor(null);
        verify(delegate).isWrapperFor(Statement.class);
    }

    @Test
    void testWrapperChecksDelegateForVendorInterface() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final VendorResultSet vendorResultSet = mock(VendorResultSet.class);
        when(raw.isWrapperFor(VendorResultSet.class)).thenReturn(true);
        when(raw.unwrap(VendorResultSet.class)).thenReturn(vendorResultSet);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);

        assertTrue(wrapped.isWrapperFor(VendorResultSet.class));
        assertSame(vendorResultSet, wrapped.unwrap(VendorResultSet.class));
        verify(raw).isWrapperFor(VendorResultSet.class);
        verify(raw).unwrap(VendorResultSet.class);
    }

    // -------------------------------------------------------------------------
    // Close, streaming drain, and close handler lifecycle
    // -------------------------------------------------------------------------

    @Test
    void streamingCloseReadsToEndOnceAndLeavesDelegateOpen() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        when(raw.next()).thenReturn(true, true, false);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, true);

        assertFalse(wrapped.isClosed());
        wrapped.close();
        wrapped.close();

        // Connector/J fails to close a streamed result while the next one streams; the statement releases it.
        verify(raw, times(3)).next();
        verify(raw, never()).close();
        assertTrue(wrapped.isClosed());
    }

    @Test
    void streamingClosePropagatesReadFailureWithoutClosingDelegate() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final SQLException readFailure = new SQLException("read failed");
        when(raw.next()).thenThrow(readFailure);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, true);

        assertSame(readFailure, assertThrows(SQLException.class, wrapped::close));
        wrapped.close();

        verify(raw).next();
        verify(raw, never()).close();
        assertTrue(wrapped.isClosed());
    }

    @Test
    void streamingCloseDoesNotReadAnAlreadyClosedDelegate() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        when(raw.isClosed()).thenReturn(true);

        ResultSetProxy.wrap(raw, true).close();

        verify(raw, never()).next();
        verify(raw, never()).close();
    }

    @Test
    void drainStreamingRowsRespectsExhaustedInnerStreamingProxy() throws SQLException {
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
        assertTrue(inner.next());
        assertFalse(inner.next());

        final ResultSetProxy outer = ResultSetProxy.wrap(inner, true);
        outer.close();
        assertEquals(2, nextCalls.get());
    }

    @Test
    void drainStreamingRowsPropagatesReachedEndToInnerProxy() throws SQLException {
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

    @Test
    void closeRunsHandlerOnceInsteadOfClosingDelegate() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, runs::incrementAndGet);

        assertFalse(wrapped.isClosed());
        wrapped.close();
        wrapped.close();

        assertEquals(1, runs.get());
        verify(raw, never()).close();
        verify(raw, never()).next();
    }

    @Test
    void failedCloseReleasesCachedLabelsAndCallbackWhilePreservingWrapperSemantics() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(raw.findColumn("id")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(7);
        final SQLException failure = new SQLException("close failed");
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, () -> {
            throw failure;
        });
        assertEquals(7, wrapped.getObject(1));
        assertEquals(7, wrapped.getObject("id"));
        final Field callbackField = ResultSetProxy.class.getDeclaredField("closeHandler");
        callbackField.setAccessible(true);
        final Object callback = callbackField.get(wrapped);

        assertSame(failure, assertThrows(SQLException.class, wrapped::close));
        assertNotSame(callback, callbackField.get(wrapped));
        for (final String name : new String[] { "columnGetters", "columnGettersByLabel", "metaData" }) {
            final Field field = ResultSetProxy.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(wrapped));
        }
        assertTrue(wrapped.reportsStatementErrorOnClose());
        assertNotSame(wrapped, ResultSetProxy.wrap(wrapped));
        wrapped.close();
        verify(raw, never()).close();
    }

    @Test
    void failingHandlerIsNotRetried() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final SQLException failure = new SQLException("drain failed");
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, () -> {
            runs.incrementAndGet();
            throw failure;
        });

        assertSame(failure, assertThrows(SQLException.class, wrapped::close));
        wrapped.close();

        assertEquals(1, runs.get());
        assertTrue(wrapped.isClosed());
        verify(raw, never()).close();
    }

    @Test
    void isClosedIsTrueAfterCloseWhileDelegateStaysOpen() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        when(raw.isClosed()).thenReturn(false);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, true, () -> {
            // Leaves the delegate to its statement.
        });

        assertFalse(wrapped.isClosed());
        wrapped.close();

        assertTrue(wrapped.isClosed());
        assertFalse(raw.isClosed());
        // readToEndOnClose does not make a handler wrapper read the rows itself.
        verify(raw, never()).next();
    }

    @Test
    void reportsStatementErrorOnCloseForAnyHandlerWrapper() {
        final ResultSet raw = mock(ResultSet.class);

        assertTrue(ResultSetProxy.wrap(raw, false, () -> {
        }).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(raw, true, () -> {
        }).reportsStatementErrorOnClose());
        assertFalse(ResultSetProxy.wrap(raw).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(raw, true).reportsStatementErrorOnClose());
        assertNull(ResultSetProxy.wrap(null, false, () -> {
        }));
    }

    @Test
    void otherWrapOverloadsDoNotReuseHandlerWrapper() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final ResultSetProxy withHandler = ResultSetProxy.wrap(raw, false, runs::incrementAndGet);

        final ResultSetProxy plain = ResultSetProxy.wrap(withHandler);
        assertNotSame(withHandler, plain);
        assertNotSame(withHandler, ResultSetProxy.wrap(withHandler, false));
        assertNotSame(withHandler, ResultSetProxy.wrap(withHandler, true));

        // Closing the plain wrapper runs the handler, which can raise the statement's error: it must not be closed quietly.
        assertTrue(plain.reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(withHandler, false).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(ResultSetProxy.wrap(withHandler)).reportsStatementErrorOnClose());

        // The new plain wrapper closes its delegate (the handler wrapper), which runs the handler once.
        plain.close();
        plain.close();
        assertEquals(1, runs.get());
        assertTrue(plain.isClosed());
        verify(raw, never()).close();
    }

    @Test
    void plainWrapperOfReadingWrapperReportsStatementErrorOnClose() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final SQLException statementError = new SQLException("SIGNAL after the first SELECT");
        when(raw.next()).thenThrow(statementError);
        final ResultSetProxy reading = ResultSetProxy.wrap(raw, true);

        final ResultSetProxy plain = ResultSetProxy.wrap(reading, false);
        assertNotSame(reading, plain);
        assertTrue(plain.reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(reading).reportsStatementErrorOnClose());

        assertSame(statementError, assertThrows(SQLException.class, plain::close));
        verify(raw, never()).close();
    }

    @Test
    void plainWrappersOfDriverResultSetDoNotReportStatementErrorOnClose() {
        final ResultSetProxy plain = ResultSetProxy.wrap(mock(ResultSet.class));

        assertFalse(plain.reportsStatementErrorOnClose());
        assertFalse(new ResultSetProxy(plain).reportsStatementErrorOnClose());
        assertFalse(ResultSetProxy.wrap(plain, false).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(plain, true).reportsStatementErrorOnClose());
    }

    // -------------------------------------------------------------------------
    // Warnings, metadata, statement & isClosed delegation
    // -------------------------------------------------------------------------

    @Test
    void testGetMetaData() throws SQLException {
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(meta);
        assertSame(meta, proxy.getMetaData());
    }

    @Test
    void testGetStatement() throws SQLException {
        final Statement stmt = mock(Statement.class);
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

    // -------------------------------------------------------------------------
    // Metadata & getter cache lifecycle
    // -------------------------------------------------------------------------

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

        verify(raw, times(1)).getMetaData();
        verify(raw, times(1)).findColumn("col");
    }

    @Test
    void labelResolvedDateConversionIsReusedByLaterIndexAccess() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        final Timestamp ts1 = new Timestamp(1_000L);
        final Timestamp ts2 = new Timestamp(2_000L);
        when(raw.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(raw.findColumn("col")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(null, new Date(1_000L));
        when(raw.getTimestamp(1)).thenReturn(ts1, ts2);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertNull(wrapped.getObject(1));
        verify(raw, times(1)).getMetaData();

        assertSame(ts1, wrapped.getObject("col"));
        verify(raw, times(1)).getMetaData();

        assertSame(ts2, wrapped.getObject(1));

        verify(raw, times(1)).getMetaData();
        verify(meta).getColumnClassName(1);
        verify(raw, times(3)).getObject(1);
        verify(raw, times(2)).getTimestamp(1);
        verify(raw, times(1)).findColumn("col");
    }

    @Test
    void cachedMetaDataIsReusedAcrossColumnsAndClearedOnClose() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        final Timestamp ts1 = new Timestamp(1_000L);
        final Timestamp ts2 = new Timestamp(2_000L);
        when(raw.getMetaData()).thenReturn(meta);
        when(raw.isClosed()).thenReturn(false);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(meta.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(raw.getObject(1)).thenReturn(new Date(1_000L));
        when(raw.getObject(2)).thenReturn(new Date(2_000L));
        when(raw.getTimestamp(1)).thenReturn(ts1);
        when(raw.getTimestamp(2)).thenReturn(ts2);

        final Field metaDataField = ResultSetProxy.class.getDeclaredField("metaData");
        metaDataField.setAccessible(true);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        assertSame(ts1, wrapped.getObject(1));
        assertSame(ts2, wrapped.getObject(2));
        verify(raw, times(1)).getMetaData();
        assertSame(meta, metaDataField.get(wrapped));

        wrapped.close();
        verify(raw, times(1)).close();
        assertNull(metaDataField.get(wrapped), "close() must clear cached metaData");
        // Plain proxy keeps isClosed() delegating to raw.isClosed() because closeCalled is tracked separately.
        assertFalse(wrapped.isClosed());

        // After close(), calling getMetaData() or getObject(1) on a plain proxy delegates without re-caching metaData.
        assertSame(meta, wrapped.getMetaData());
        verify(raw, times(2)).getMetaData();
        assertNull(metaDataField.get(wrapped), "post-close getMetaData() must not re-cache metaData");

        // One snapshot serves the column count and temporal conversion within the same read.
        // A later read must still ask the driver again because this wrapper has been closed.
        assertSame(ts1, wrapped.getObject(1));
        verify(raw, times(3)).getMetaData();
        assertSame(ts2, wrapped.getObject(2));
        verify(raw, times(4)).getMetaData();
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
        verify(raw, times(1)).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closedStreamingAndCloseHandlerWrappersDoNotRecacheMetaData(final boolean useCloseHandler) throws Exception {
        final Field metaDataField = ResultSetProxy.class.getDeclaredField("metaData");
        metaDataField.setAccessible(true);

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
        verify(raw, times(3)).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(classes = { Date.class, Timestamp.class })
    void aDateFirstDoesNotForceTemporalReadsThroughAnAliasOrIndex(final Class<?> declared) throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-10-11");
        final Timestamp time = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(declared.getName());
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.findColumn("VALUE")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(date, "alias", "index", "original", date);
        when(raw.getTimestamp(1)).thenReturn(time);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame(declared == Date.class ? date : time, wrapped.getObject("value"));
        assertEquals("alias", wrapped.getObject("VALUE"));
        assertEquals("index", wrapped.getObject(1));
        assertEquals("original", wrapped.getObject("value"));
        assertSame(declared == Date.class ? date : time, wrapped.getObject(1));
        verify(metadata).getColumnClassName(1);
        verify(raw, never()).getDate(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void labelFirstMixedColumnKeepsItsGenericGetterAcrossIndexesAndAliases(final boolean useIndex) throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.findColumn("VALUE")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("first", Date.valueOf("2026-10-11"), "last", Date.valueOf("2026-10-11"));
        when(raw.getTimestamp(1)).thenReturn(timestamp);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertEquals("first", wrapped.getObject("value"));
        verify(raw, never()).getMetaData();
        assertSame(timestamp, useIndex ? wrapped.getObject(1) : wrapped.getObject("VALUE"));
        assertEquals("last", useIndex ? wrapped.getObject(1) : wrapped.getObject("VALUE"));
        assertSame(timestamp, wrapped.getObject("value"));
        verify(metadata).getColumnClassName(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void getObject_dateAfterTextInGenericColumn_reusesMetadataAndPreservesOtherTypes(final boolean byLabel) throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Date date = Date.valueOf("2026-10-11");
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        when(raw.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata requested twice"));
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Object.class.getName());
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("text", date, timestamp);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertSame("text", wrapped.getObject(1));
        assertSame(date, byLabel ? wrapped.getObject("value") : wrapped.getObject(1));
        assertSame(timestamp, wrapped.getObject(1));
        verify(raw).getMetaData();
    }

    @Test
    void mixedOracleTimestampsAfterTextKeepTheGenericGetter() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp plain = Timestamp.valueOf("2026-10-11 12:34:56.123456789");
        final Timestamp zoned = Timestamp.valueOf("2026-10-11 02:34:56");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("first", new oracle.sql.TIMESTAMP(plain), new oracle.sql.TIMESTAMPLTZ(), "last");
        when(raw.getTimestamp(1)).thenReturn(zoned);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertEquals("first", wrapped.getObject(1));
        assertEquals(plain, wrapped.getObject(1));
        assertSame(zoned, wrapped.getObject("value"));
        assertEquals("last", wrapped.getObject("value"));
        verify(metadata, never()).getColumnClassName(1);
        verify(raw).getTimestamp(1);
    }

    @Test
    void aDateReadUsesOneMetadataSnapshotEvenWhenTheWrapperIsClosed() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp timestamp = Timestamp.valueOf("2026-10-11 12:34:56");
        when(raw.getMetaData()).thenReturn(metadata).thenThrow(new SQLException("metadata requested twice"));
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(raw.getObject(1)).thenReturn(Date.valueOf("2026-10-11"));
        when(raw.getTimestamp(1)).thenReturn(timestamp);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, () -> {
        });
        wrapped.close();

        assertSame(timestamp, wrapped.getObject(1));
        verify(raw).getMetaData();
        assertCachesReleased(wrapped);
    }

    @Test
    void closeDuringColumnLookupDoesNotRecreateTheCacheOrLoseTheDriverValue() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, () -> {
        });
        final Object value = new Object();
        when(raw.findColumn("value")).thenAnswer(invocation -> {
            wrapped.close();
            return 1;
        });
        when(raw.getObject(1)).thenReturn(value);

        assertSame(value, wrapped.getObject("value"));
        assertCachesReleased(wrapped);
    }

    @Test
    void readsAfterClosingTheWrapperStillConvertValuesWithoutRetainingLookups() throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Timestamp time = Timestamp.valueOf("2026-10-11 12:34:56.000000001");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(raw.getObject(1)).thenReturn(Date.valueOf("2026-10-11"));
        when(raw.getTimestamp(1)).thenReturn(time);
        when(raw.findColumn("created")).thenReturn(1);

        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw, false, () -> {
            // The statement owns the cursor and leaves it open.
        });
        assertSame(time, wrapped.getObject(1));
        assertSame(time, wrapped.getObject("created"));
        wrapped.close();

        assertSame(time, wrapped.getObject(1));
        assertSame(time, wrapped.getObject("created"));
        assertCachesReleased(wrapped);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void driverErrorsAfterCloseDoNotRecreateLookupCaches(final int index) throws Exception {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException closed = new SQLException("cursor closed");
        when(raw.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(raw.getObject(index)).thenThrow(closed);
        when(raw.findColumn("created")).thenThrow(closed);
        final ResultSetProxy wrapped = ResultSetProxy.wrap(raw);
        wrapped.close();

        assertSame(closed, assertThrows(SQLException.class, () -> wrapped.getObject(index)));
        assertSame(closed, assertThrows(SQLException.class, () -> wrapped.getObject("created")));
        assertCachesReleased(wrapped);
    }

    // -------------------------------------------------------------------------
    // Null metadata tolerance
    // -------------------------------------------------------------------------

    @Test
    void getObjectByIndexReadsFromTheDelegateWhenMetadataIsNull() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final Date date = Date.valueOf("2026-01-02");
        when(raw.getMetaData()).thenReturn(null);
        when(raw.getObject(1)).thenReturn("text", (Object) null);
        when(raw.getObject(2)).thenReturn(date);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);

        assertEquals("text", wrapped.getObject(1));
        assertNull(wrapped.getObject(1));
        assertSame(date, wrapped.getObject(2));
        // No getter strategy is cached without a column count: every read goes to the delegate.
        assertSame(date, wrapped.getObject(2));
        verify(raw, times(2)).getObject(1);
        verify(raw, times(2)).getObject(2);
    }

    @Test
    void getObjectByIndexKeepsTheDriverFailureWhenMetadataIsNull() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final SQLException invalidIndex = new SQLException("invalid column index");
        when(raw.getMetaData()).thenReturn(null);
        when(raw.getObject(9)).thenThrow(invalidIndex);

        assertSame(invalidIndex, assertThrows(SQLException.class, () -> ResultSetProxy.wrap(raw).getObject(9)));
    }

    @Test
    void getObjectByLabelAndIndexBothWorkWhenMetadataIsNull() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final Date date = Date.valueOf("2026-01-02");
        when(raw.getMetaData()).thenReturn(null);
        when(raw.findColumn("d")).thenReturn(1);
        when(raw.getObject(1)).thenReturn(date);
        when(raw.getDate(1)).thenReturn(date);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);

        assertEquals(date, wrapped.getObject("d"));
        assertEquals(date, wrapped.getObject(1));
        assertEquals(date, wrapped.getObject("d"));
    }

    @Test
    void getObjectByIndexMaterializesLobsLikeTheLabelFormWhenMetadataIsNull() throws SQLException {
        final byte[] bytes = { 1, 2, 3 };
        final ResultSet raw = mock(ResultSet.class);
        when(raw.getMetaData()).thenReturn(null);
        when(raw.findColumn("b")).thenReturn(1);
        when(raw.findColumn("c")).thenReturn(2);

        final List<Blob> blobs = new ArrayList<>();
        final List<Clob> clobs = new ArrayList<>();
        when(raw.getObject(1)).thenAnswer(inv -> {
            final Blob blob = mock(Blob.class);
            when(blob.length()).thenReturn(3L);
            when(blob.getBytes(1, 3)).thenReturn(bytes);
            blobs.add(blob);
            return blob;
        });
        when(raw.getObject(2)).thenAnswer(inv -> {
            final Clob clob = mock(Clob.class);
            when(clob.length()).thenReturn(4L);
            when(clob.getSubString(1, 4)).thenReturn("text");
            clobs.add(clob);
            return clob;
        });

        final ResultSet wrapped = ResultSetProxy.wrap(raw);

        assertArrayEquals(bytes, (byte[]) wrapped.getObject(1));
        assertEquals("text", wrapped.getObject(2));
        assertArrayEquals(bytes, (byte[]) wrapped.getObject(1));
        assertEquals("text", wrapped.getObject(2));
        assertArrayEquals(bytes, (byte[]) wrapped.getObject("b"));
        assertEquals("text", wrapped.getObject("c"));
        assertArrayEquals(bytes, (byte[]) wrapped.getObject(1));
        assertEquals("text", wrapped.getObject(2));

        assertEquals(4, blobs.size());
        assertEquals(4, clobs.size());

        for (final Blob blob : blobs) {
            verify(blob).free();
        }

        for (final Clob clob : clobs) {
            verify(clob).free();
        }
    }

    @Test
    void getObjectByIndexFreesALobThatFailsToMaterializeWhenMetadataIsNull() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        final SQLException readFailure = new SQLException("lob read");
        when(raw.getMetaData()).thenReturn(null);
        when(raw.getObject(1)).thenReturn(blob);
        when(blob.length()).thenThrow(readFailure);

        assertSame(readFailure, assertThrows(SQLException.class, () -> ResultSetProxy.wrap(raw).getObject(1)));
        verify(blob).free();
    }

    @Test
    void getObjectByIndexUsesMetadataOnceTheDriverReportsIt() throws SQLException {
        final ResultSet raw = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(raw.getMetaData()).thenReturn(null, metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(raw.getObject(1)).thenReturn("a", "b", "c");

        final ResultSet wrapped = ResultSetProxy.wrap(raw);

        assertEquals("a", wrapped.getObject(1));
        assertEquals("b", wrapped.getObject(1));
        assertEquals("c", wrapped.getObject(1));
        verify(metadata).getColumnCount();
    }

    @Test
    void getObject_oracleDateAfterTextWithoutMetadata_preservesTimeByLabel() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 08:09:10");
        final ResultSet raw = mock(ResultSet.class);
        when(raw.findColumn("value")).thenReturn(1);
        when(raw.getObject(1)).thenReturn("text", new oracle.sql.DATE(timestamp), "tail");
        when(raw.getTimestamp(1)).thenReturn(timestamp);

        final ResultSet wrapped = ResultSetProxy.wrap(raw);
        assertEquals("text", wrapped.getObject("value"));
        assertSame(timestamp, wrapped.getObject("value"));
        assertEquals("tail", wrapped.getObject("value"));
        verify(raw).findColumn("value");
    }

    @Test
    void oracleTemporalValuesAreConvertedWithoutMetadataByLabelAndIndex() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 12:34:56.123456789");
        final Timestamp zoned = Timestamp.valueOf("2026-10-15 01:02:03");
        final Timestamp date = Timestamp.valueOf("2026-10-15 08:09:10");
        final ResultSet raw = mock(ResultSet.class);
        when(raw.getMetaData()).thenReturn(null);
        when(raw.findColumn("ts")).thenReturn(1);
        when(raw.findColumn("tz")).thenReturn(2);
        when(raw.findColumn("ltz")).thenReturn(3);
        when(raw.findColumn("d")).thenReturn(4);
        when(raw.getObject(1)).thenAnswer(inv -> new oracle.sql.TIMESTAMP(timestamp));
        when(raw.getObject(2)).thenAnswer(inv -> new oracle.sql.TIMESTAMPTZ());
        when(raw.getObject(3)).thenAnswer(inv -> new oracle.sql.TIMESTAMPLTZ());
        when(raw.getObject(4)).thenAnswer(inv -> new oracle.sql.DATE(date));
        when(raw.getTimestamp(2)).thenReturn(zoned);
        when(raw.getTimestamp(3)).thenReturn(zoned);
        when(raw.getTimestamp(4)).thenReturn(date);

        final ResultSet byLabel = ResultSetProxy.wrap(raw);
        assertEquals(timestamp, byLabel.getObject("ts"));
        assertSame(zoned, byLabel.getObject("tz"));
        assertSame(zoned, byLabel.getObject("ltz"));
        assertSame(date, byLabel.getObject("d"));

        final ResultSet byIndex = ResultSetProxy.wrap(raw);
        assertEquals(timestamp, byIndex.getObject(1));
        assertSame(zoned, byIndex.getObject(2));
        assertSame(zoned, byIndex.getObject(3));
        assertSame(date, byIndex.getObject(4));
        // Later rows are converted again: no getter is cached without metadata.
        assertEquals(timestamp, byIndex.getObject(1));
        assertEquals(timestamp, byLabel.getObject("ts"));
    }

    @Test
    void aDateAsksTheDriverForItsMetadataOncePerRead() throws SQLException {
        final Date date = Date.valueOf("2026-01-02");
        final ResultSet raw = mock(ResultSet.class);
        when(raw.getMetaData()).thenReturn(null).thenThrow(new SQLException("second lookup"));
        when(raw.getObject(1)).thenReturn(date);
        assertSame(date, ResultSetProxy.wrap(raw).getObject(1));
        verify(raw, times(1)).getMetaData();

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

    @Test
    void everyReadOfADateAsksForMissingMetadataAgain() throws SQLException {
        final Timestamp timestamp = Timestamp.valueOf("2026-10-15 08:09:10");
        final Date date = Date.valueOf("2026-10-15");
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final ResultSet raw = mock(ResultSet.class);
        when(raw.getMetaData()).thenReturn(null, null, metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnClassName(1)).thenReturn(Timestamp.class.getName());
        when(raw.getObject(1)).thenReturn(date);
        when(raw.getTimestamp(1)).thenReturn(timestamp);
        final ResultSet wrapped = ResultSetProxy.wrap(raw);

        assertSame(date, wrapped.getObject(1));
        assertSame(date, wrapped.getObject(1));
        assertSame(timestamp, wrapped.getObject(1));
        verify(raw, times(3)).getMetaData();
    }

    private static void assertCachesReleased(final ResultSetProxy target) throws ReflectiveOperationException {
        for (final String name : new String[] { "columnGetters", "columnGettersByLabel", "resolvedColumns", "metaData" }) {
            final Field field = ResultSetProxy.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(target), name);
        }
    }

    private interface VendorResultSet extends ResultSet {
        // Test-only vendor extension.
    }
}
