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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Direct tests of {@link ResultSetProxy#wrap(ResultSet, boolean, com.landawn.abacus.util.Throwables.Runnable)}: the
 * close handler replaces closing the delegate and runs at most once.
 */
@Tag("2025") // included by AbacusJdbcTestSuite
class ResultSetProxyCloseHandlerTest {

    @Test
    void closeRunsHandlerOnceInsteadOfClosingDelegate() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, runs::incrementAndGet);

        assertFalse(proxy.isClosed());
        proxy.close();
        proxy.close();

        assertEquals(1, runs.get());
        verify(delegate, never()).close();
        verify(delegate, never()).next();
    }

    @Test
    void failedCloseReleasesCachedLabelsAndCallbackWhilePreservingWrapperSemantics() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(delegate.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(delegate.findColumn("id")).thenReturn(1);
        when(delegate.getObject(1)).thenReturn(7);
        final SQLException failure = new SQLException("close failed");
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
            throw failure;
        });
        assertEquals(7, proxy.getObject(1));
        assertEquals(7, proxy.getObject("id"));
        final var callbackField = ResultSetProxy.class.getDeclaredField("closeHandler");
        callbackField.setAccessible(true);
        final Object callback = callbackField.get(proxy);

        assertSame(failure, assertThrows(SQLException.class, proxy::close));
        assertNotSame(callback, callbackField.get(proxy));
        for (final String name : new String[] { "columnGetters", "columnGettersByLabel", "metaData" }) {
            final var field = ResultSetProxy.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(proxy));
        }
        assertTrue(proxy.reportsStatementErrorOnClose());
        assertNotSame(proxy, ResultSetProxy.wrap(proxy));
        proxy.close();
        verify(delegate, never()).close();
    }

    @Test
    void failingHandlerIsNotRetried() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final SQLException failure = new SQLException("drain failed");
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
            runs.incrementAndGet();
            throw failure;
        });

        assertSame(failure, assertThrows(SQLException.class, proxy::close));
        proxy.close();

        assertEquals(1, runs.get());
        assertTrue(proxy.isClosed());
        verify(delegate, never()).close();
    }

    @Test
    void isClosedIsTrueAfterCloseWhileDelegateStaysOpen() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.isClosed()).thenReturn(false);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, true, () -> {
            // Leaves the delegate to its statement.
        });

        assertFalse(proxy.isClosed());
        proxy.close();

        assertTrue(proxy.isClosed());
        assertFalse(delegate.isClosed());
        // readToEndOnClose does not make a handler wrapper read the rows itself.
        verify(delegate, never()).next();
    }

    @Test
    void reportsStatementErrorOnCloseForAnyHandlerWrapper() {
        final ResultSet delegate = mock(ResultSet.class);

        assertTrue(ResultSetProxy.wrap(delegate, false, () -> {
        }).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(delegate, true, () -> {
        }).reportsStatementErrorOnClose());
        assertFalse(ResultSetProxy.wrap(delegate).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(delegate, true).reportsStatementErrorOnClose());
        assertNull(ResultSetProxy.wrap(null, false, () -> {
        }));
    }

    @Test
    void otherWrapOverloadsDoNotReuseHandlerWrapper() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final AtomicInteger runs = new AtomicInteger();
        final ResultSetProxy withHandler = ResultSetProxy.wrap(delegate, false, runs::incrementAndGet);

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
        verify(delegate, never()).close();
    }

    // A plain wrapper of a reading (MySQL streaming) wrapper closes it, which reads the unread rows: it reports the flag too.
    @Test
    void plainWrapperOfReadingWrapperReportsStatementErrorOnClose() throws SQLException {
        final ResultSet delegate = mock(ResultSet.class);
        final SQLException statementError = new SQLException("SIGNAL after the first SELECT");
        when(delegate.next()).thenThrow(statementError);
        final ResultSetProxy reading = ResultSetProxy.wrap(delegate, true);

        final ResultSetProxy plain = ResultSetProxy.wrap(reading, false);
        assertNotSame(reading, plain);
        assertTrue(plain.reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(reading).reportsStatementErrorOnClose());

        assertSame(statementError, assertThrows(SQLException.class, plain::close));
        verify(delegate, never()).close();
    }

    // Plain wrappers, also nested ones, of a driver result set do not report it.
    @Test
    void plainWrappersOfDriverResultSetDoNotReportStatementErrorOnClose() {
        final ResultSetProxy plain = ResultSetProxy.wrap(mock(ResultSet.class));

        assertFalse(plain.reportsStatementErrorOnClose());
        assertFalse(new ResultSetProxy(plain).reportsStatementErrorOnClose());
        assertFalse(ResultSetProxy.wrap(plain, false).reportsStatementErrorOnClose());
        assertTrue(ResultSetProxy.wrap(plain, true).reportsStatementErrorOnClose());
    }
}
