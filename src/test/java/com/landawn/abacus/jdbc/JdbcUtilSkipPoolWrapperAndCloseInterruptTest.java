package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

/**
 * {@link JdbcUtil#skip(ResultSet, long)} records a rejected {@code absolute()} by the driver result set a pool wrapper
 * reveals through {@code unwrap(ResultSet.class)}, and the close of an extracted result set restores the interrupt flag
 * for an undeclared {@link InterruptedException} it attaches to the extraction failure.
 */
class JdbcUtilSkipPoolWrapperAndCloseInterruptTest extends TestBase {

    /** A connection pool's result-set wrapper class (HikariProxyResultSet, c3p0 NewProxyResultSet, DBCP DelegatingResultSet). */
    interface PoolResultSet extends ResultSet {
    }

    /** The result-set class of a driver that rejects {@code absolute()}. */
    interface NoAbsoluteDriverResultSet extends ResultSet {
    }

    /** The result-set class of a driver that supports {@code absolute()}. */
    interface ScrollingDriverResultSet extends ResultSet {
    }

    @AfterEach
    void clearRecords() {
        JdbcUtil.clearAbsoluteNotSupportedRecords();
        Thread.interrupted();
    }

    @Test
    void skip_cannotRecordDriverSupportWhenUnwrapThrowsAVirtualMachineError() throws SQLException {
        final PoolResultSet wrapper = rejectingPoolWrapper();
        final OutOfMemoryError failure = new OutOfMemoryError("unwrapping driver");
        when(wrapper.unwrap(ResultSet.class)).thenThrow(failure);

        assertSame(failure, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.skip(wrapper, 2L)));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(wrapper.getClass()));
        verify(wrapper).absolute(2);
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "true,true" })
    void closingDuringASkipPositionCheckLeavesTheBorrowedCursorAlone(final boolean absoluteFails, final boolean closeInAfterLast) throws SQLException {
        final PoolResultSet cursor = scrollable(PoolResultSet.class);
        try (var rows = JdbcUtil.stream(cursor, rs -> rs.getInt(1))) {
            // Row zero after absolute() normally needs more driver calls to locate the cursor.
            when(cursor.getRow()).thenReturn(1).thenAnswer(invocation -> {
                if (!closeInAfterLast) {
                    rows.close();
                }
                return 0;
            });
            if (absoluteFails) {
                when(cursor.absolute(4)).thenThrow(new SQLException("scroll failed"));
            }
            if (closeInAfterLast) {
                when(cursor.isAfterLast()).thenAnswer(invocation -> {
                    rows.close();
                    return false;
                });
            }
            final ObjIteratorEx<Integer> iterator = (ObjIteratorEx<Integer>) Stream.iteratorWithoutCloseWarning(rows);
            iterator.advance(3);
            assertFalse(iterator.hasNext());
        }

        verify(cursor).absolute(4);
        verify(cursor, times(closeInAfterLast ? 1 : 0)).isAfterLast();
        verify(cursor, never()).isBeforeFirst();
        verify(cursor, never()).last();
        verify(cursor, never()).next();
        verify(cursor, never()).close();
    }

    private static <T extends ResultSet> T scrollable(final Class<T> type) throws SQLException {
        final T rs = mock(type);
        when(rs.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(rs.isAfterLast()).thenReturn(false);
        return rs;
    }

    /** A pool wrapper at row 0 whose {@code absolute()} is rejected and whose {@code next()} always finds a row. */
    private static PoolResultSet rejectingPoolWrapper() throws SQLException {
        final PoolResultSet wrapper = scrollable(PoolResultSet.class);
        when(wrapper.getRow()).thenReturn(0);
        when(wrapper.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(wrapper.next()).thenReturn(true);
        return wrapper;
    }

    // One driver behind a pool rejecting absolute() made every other driver behind the same pool skip row by row.
    @Test
    void recordsTheDriverClassThatAPoolWrapperUnwrapsTo() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejectingDriver);

        assertEquals(3L, JdbcUtil.skip(rejecting, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));

        // The same driver behind the same pool: iterated directly, absolute() is not tried again.
        assertEquals(2L, JdbcUtil.skip(rejecting, 2L));
        verify(rejecting, times(1)).absolute(anyInt());

        // Another driver behind a wrapper of the same pool class still uses absolute().
        final ScrollingDriverResultSet scrollingDriver = mock(ScrollingDriverResultSet.class);
        final PoolResultSet scrolling = scrollable(PoolResultSet.class);
        when(scrolling.getRow()).thenReturn(0, 3);
        when(scrolling.absolute(3)).thenReturn(true);
        when(scrolling.unwrap(ResultSet.class)).thenReturn(scrollingDriver);

        assertEquals(3L, JdbcUtil.skip(scrolling, 3L));
        verify(scrolling).absolute(3);
        verify(scrolling, never()).next();
    }

    @Test
    void aNewlyRejectedDriverIsUnwrappedOnlyOncePerSkip() throws SQLException {
        final PoolResultSet first = rejectingPoolWrapper();
        final NoAbsoluteDriverResultSet firstDriver = mock(NoAbsoluteDriverResultSet.class);
        when(first.unwrap(ResultSet.class)).thenReturn(firstDriver);
        assertEquals(2L, JdbcUtil.skip(first, 2L));

        // After one rejection the next wrapper is unwrapped before the call to absolute().
        final PoolResultSet second = rejectingPoolWrapper();
        when(second.unwrap(ResultSet.class)).thenReturn(second);
        assertEquals(2L, JdbcUtil.skip(second, 2L));
        verify(second).unwrap(ResultSet.class);
        verify(second).absolute(2);
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(second.getClass()));
    }

    @Test
    void recordsTheDriverClassBehindAResultSetProxyAroundAPoolWrapper() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejectingDriver);

        assertEquals(3L, JdbcUtil.skip(ResultSetProxy.wrap(rejecting), 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));
    }

    // A JDK proxy is never recorded itself, but the driver it unwraps to is.
    @Test
    void recordsTheDriverClassThatAJdkProxyUnwrapsTo() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet target = rejectingPoolWrapper();
        when(target.unwrap(ResultSet.class)).thenReturn(rejectingDriver);
        final ResultSet jdkProxy = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    try {
                        return method.invoke(target, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        assertEquals(3L, JdbcUtil.skip(jdkProxy, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(jdkProxy.getClass()));
    }

    // A wrapper that unwraps to itself (DBCP's DelegatingResultSet) is keyed by its own class, as before.
    @Test
    void keysAWrapperThatUnwrapsToItselfByItsOwnClass() throws Exception {
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejecting);

        assertEquals(3L, JdbcUtil.skip(rejecting, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));

        assertEquals(2L, JdbcUtil.skip(rejecting, 2L));
        verify(rejecting, times(1)).absolute(anyInt());
    }

    // unwrap() is only a probe: whatever it throws, the wrapper's own class is the key and skip() is unaffected.
    @Test
    void keysAWrapperWhoseUnwrapFailsByItsOwnClass() throws Exception {
        final PoolResultSet sqlFailure = rejectingPoolWrapper();
        when(sqlFailure.unwrap(ResultSet.class)).thenThrow(new SQLException("not a wrapper"));

        assertEquals(3L, JdbcUtil.skip(sqlFailure, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(sqlFailure.getClass()));
        assertEquals(2L, JdbcUtil.skip(sqlFailure, 2L));
        verify(sqlFailure, times(1)).absolute(anyInt());

        JdbcUtil.clearAbsoluteNotSupportedRecords();

        // A pre-JDBC 4 driver without unwrap().
        final PoolResultSet linkageFailure = rejectingPoolWrapper();
        when(linkageFailure.unwrap(ResultSet.class)).thenThrow(new AbstractMethodError("unwrap"));

        assertEquals(3L, JdbcUtil.skip(linkageFailure, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(linkageFailure.getClass()));
    }

    // An undeclared InterruptedException of the probe is swallowed: the interrupt request is kept.
    @Test
    void restoresTheInterruptFlagForAnUndeclaredInterruptedExceptionOfUnwrap() throws Exception {
        final PoolResultSet interrupting = rejectingPoolWrapper();
        when(interrupting.unwrap(ResultSet.class)).thenAnswer(call -> {
            throw new InterruptedException("unwrap interrupted");
        });

        assertEquals(3L, JdbcUtil.skip(interrupting, 3L));
        assertTrue(Thread.interrupted());
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(interrupting.getClass()));
    }

    private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
        @SuppressWarnings("unchecked")
        final E toThrow = (E) e;
        throw toThrow;
    }

    // Attached as suppressed to the mapping failure, an undeclared InterruptedException of the close handler took the
    // thread's interrupt request with it.
    @Test
    void restoresTheInterruptFlagWhenTheCloseHandlersInterruptedExceptionIsSuppressed() {
        final InterruptedException interrupted = new InterruptedException("close handler interrupted");
        final ResultSet rs = ResultSetProxy.wrap(mock(ResultSet.class), false, () -> sneakyThrow(interrupted));
        final SQLException mappingFailure = new SQLException("mapping failed");

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
            throw mappingFailure;
        }));

        assertSame(mappingFailure, thrown);
        assertSame(interrupted, thrown.getSuppressed()[0]);
        assertTrue(Thread.interrupted());
    }

    // After a successful extraction the close failure propagates itself: the flag is left to the caller.
    @Test
    void propagatesTheCloseHandlersInterruptedExceptionAfterASuccessfulExtraction() {
        final InterruptedException interrupted = new InterruptedException("close handler interrupted");
        final ResultSet rs = ResultSetProxy.wrap(mock(ResultSet.class), false, () -> sneakyThrow(interrupted));

        Throwable thrown = null;

        try {
            JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> "ok");
        } catch (final Throwable e) {
            thrown = e;
        }

        assertSame(interrupted, thrown);
        assertFalse(Thread.interrupted());
    }

    // A streaming wrapper reading the unread rows on close: same rule.
    @Test
    void restoresTheInterruptFlagWhenTheReadToEndInterruptedExceptionIsSuppressed() throws Exception {
        final InterruptedException interrupted = new InterruptedException("read interrupted");
        final ResultSet driver = mock(ResultSet.class);
        when(driver.next()).thenAnswer(call -> {
            throw interrupted;
        });
        final ResultSet rs = ResultSetProxy.wrap(driver, true);
        final IllegalStateException mappingFailure = new IllegalStateException("mapping failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
                    throw mappingFailure;
                }));

        assertSame(mappingFailure, thrown);
        assertSame(interrupted, thrown.getSuppressed()[0]);
        assertTrue(Thread.interrupted());
    }
}
