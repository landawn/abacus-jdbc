package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.SQLXML;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JdbcUtilUndeliveredQueryTest extends JdbcUtilTestSupport {
    private static final String SQL = "SELECT payload FROM docs";

    private void rows(final Object first, final Object second) throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failureReleasesOnlyHandlesThatWereNotBoundInputs(final boolean releaseConnection) throws SQLException {
        final Array input = mock(Array.class);
        final Array owned = mock(Array.class);
        rows(input, owned);
        final AssertionError failure = new AssertionError("close");
        if (releaseConnection) {
            doThrow(failure).when(mockConnection).close();
            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil
                    .runIgnoringSpringTransaction(() -> JdbcUtil.executeQuery(mockDataSource, "SELECT :payload", java.util.Map.of("payload", input)))));
        } else {
            doThrow(failure).when(mockPreparedStatement).close();
            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockConnection, "SELECT ?", input)));
        }
        verify(input, never()).free();
        verify(owned).free();

        // A subsequent unrelated read on this thread must not inherit the failed statement's inputs.
        JdbcUtil.releaseUndeliveredHandle(input, failure);
        verify(input).free();
    }

    @Test
    void materializingAnEchoedLobLeavesTheInputOpen() throws SQLException {
        final java.sql.Blob input = mock(java.sql.Blob.class);
        rows(input, null);
        when(input.length()).thenReturn(0L);
        JdbcUtil.executeQuery(mockConnection, "SELECT ?", input);
        verify(input, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedCursorOrStatementCloseReleasesEachUndeliveredHandleOnce(final boolean cursor) throws SQLException {
        final Array array = mock(Array.class);
        rows(array, array);
        final AssertionError failure = new AssertionError("close");
        final SQLException cleanup = new SQLException("free");
        doThrow(cleanup).when(array).free();
        if (cursor) {
            doThrow(failure).when(mockResultSet).close();
        } else {
            doThrow(failure).when(mockPreparedStatement).close();
        }

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockConnection, SQL)));
        verify(array).free();
        assertSame(cleanup, failure.getSuppressed()[0]);
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void failedStatementCloseReleasesHandlesBeforeReturningTheConnection() throws SQLException {
        final Array array = mock(Array.class);
        rows(array, null);
        final AssertionError failure = new AssertionError("statement close");
        doThrow(failure).when(mockPreparedStatement).close();

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockDataSource, SQL)));
        final var order = inOrder(array, mockConnection);
        order.verify(array).free();
        order.verify(mockConnection).close();
    }

    @Test
    void failedConnectionReleaseAlsoPreventsDelivery() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final Array array = mock(Array.class);
        rows(xml, array);
        final AssertionError failure = new AssertionError("release");
        doThrow(failure).when(mockConnection).close();

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.executeQuery(mockDataSource, SQL))));
        verify(xml).free();
        verify(array).free();
        verify(mockConnection).close();
    }

    @Test
    void successfulDeliveryTransfersOwnershipEvenWhenQuietCloseLogsAnException() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        rows(xml, null);
        doThrow(new SQLException("close")).when(mockPreparedStatement).close();

        final var result = JdbcUtil.executeQuery(mockConnection, SQL);
        assertEquals(2, result.size());
        assertSame(xml, result.get(0, 0));
        verify(xml, never()).free();
    }
}
