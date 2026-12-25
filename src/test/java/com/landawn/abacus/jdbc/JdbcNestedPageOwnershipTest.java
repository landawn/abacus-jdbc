package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Iterator;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.Stream;

class JdbcNestedPageOwnershipTest extends JdbcUtilTestSupport {
    private static final String OUTER = "SELECT tags FROM documents";
    private static final String INNER = "SELECT tags FROM revisions";

    private ResultSet cursor(final Array first, final Array... remaining) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        when(rows.getMetaData()).thenReturn(mockResultSetMetaData);
        final var next = when(rows.next()).thenReturn(true);
        for (int i = 0; i < remaining.length; i++) {
            next.thenReturn(true);
        }
        next.thenReturn(false);
        when(rows.getObject(1)).thenReturn(first, (Object[]) remaining);
        return rows;
    }

    @Test
    void nestedFailuresRespectBothDeliveredPagesAndRestoreTheOuterScope() throws SQLException {
        final Array outer = mock(Array.class);
        final Array inner = mock(Array.class);
        final Array discardedInner = mock(Array.class);
        final Array discardedOuter = mock(Array.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("tags");
        final ResultSet outerFirst = cursor(outer);
        final ResultSet outerSecond = cursor(outer, discardedOuter);
        final ResultSet innerFirst = cursor(inner);
        final ResultSet innerSecond = cursor(outer, inner, discardedInner);
        final SQLException innerFailure = new SQLException("inner cursor");
        final SQLException outerFailure = new SQLException("outer cursor");
        doThrow(innerFailure).when(innerSecond).close();
        doThrow(outerFailure).when(outerSecond).close();

        final PreparedStatement first = mock(PreparedStatement.class);
        final PreparedStatement second = mock(PreparedStatement.class);
        final PreparedStatement nestedFirst = mock(PreparedStatement.class);
        final PreparedStatement nestedSecond = mock(PreparedStatement.class);
        when(mockConnection.prepareStatement(OUTER)).thenReturn(first, second);
        when(mockConnection.prepareStatement(INNER)).thenReturn(nestedFirst, nestedSecond);
        when(first.executeQuery()).thenReturn(outerFirst);
        when(nestedFirst.executeQuery()).thenReturn(innerFirst);
        when(nestedSecond.executeQuery()).thenReturn(innerSecond);
        // The driver's callback starts a second traversal while the outer page is being read.
        when(second.executeQuery()).thenAnswer(call -> {
            readThenFail(INNER, inner, innerFailure);
            verify(discardedInner).free();
            verify(outer, never()).free();
            verify(inner, never()).free();
            return outerSecond;
        });

        readThenFail(OUTER, outer, outerFailure);
        verify(discardedOuter).free();
        verify(outer, never()).free();
        verify(inner, never()).free();

        // Neither traversal may keep protecting its handles during a later independent operation.
        JdbcUtil.releaseUndeliveredHandle(outer, null);
        JdbcUtil.releaseUndeliveredHandle(inner, null);
        verify(outer).free();
        verify(inner).free();
    }

    private void readThenFail(final String sql, final Array delivered, final SQLException failure) {
        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, sql, 3, (query, previous) -> {
        })) {
            final Iterator<Dataset> iterator = Stream.iteratorWithoutCloseWarning(pages);
            final Dataset page = iterator.next();
            assertSame(delivered, page.get(0, 0));
            assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
            assertFalse(iterator.hasNext());
        }
    }
}
