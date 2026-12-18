package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The internal list collectors behind {@code AbstractQuery.list(filter, mapper, maxResult)} read nothing for a
 * non-positive limit, for both the {@code RowMapper} and the {@code BiRowMapper} adapter.
 */
class JdbcRowCollectorNegativeLimitTest extends TestBase {

    private static ResultSet oneRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(1);
        return rs;
    }

    @Test
    void biRowMapperCollectorWithNegativeLimitReadsNothing() throws SQLException {
        final ResultSet rs = oneRow();

        final List<Object> rows = Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), -1).apply(rs);

        assertTrue(rows.isEmpty());
        verify(rs, never()).next();
    }

    @Test
    void rowMapperCollectorWithNegativeLimitReadsNothing() throws SQLException {
        final ResultSet rs = oneRow();

        final List<Object> rows = Jdbc.rowCollector(Jdbc.RowFilter.ALWAYS_TRUE, r -> r.getObject(1), -1).apply(rs);

        assertTrue(rows.isEmpty());
        verify(rs, never()).next();
    }

    @Test
    void positiveLimitStillReadsTheRows() throws SQLException {
        final List<Object> rows = Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), 5).apply(oneRow());

        assertEquals(List.of(1), rows);
    }

    @Test
    void zeroLimitDoesNotAdvanceTheCursor() throws SQLException {
        final ResultSet rs = oneRow();
        final ResultSet biRs = oneRow();

        assertTrue(Jdbc.rowCollector(Jdbc.RowFilter.ALWAYS_TRUE, r -> r.getObject(1), 0).apply(rs).isEmpty());
        assertTrue(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), 0).apply(biRs).isEmpty());
        verify(rs, never()).next();
        verify(biRs, never()).next();
    }

    @Test
    void rowsRejectedByTheFilterDoNotConsumeTheLimit() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final AtomicInteger row = new AtomicInteger();
        when(rs.next()).thenAnswer(invocation -> row.incrementAndGet() <= 3);
        when(rs.getInt(1)).thenAnswer(invocation -> row.get());

        // Row 1 is rejected, so a limit of 1 still delivers row 2 and never advances to row 3.
        final List<Integer> rows = Jdbc.rowCollector(r -> r.getInt(1) % 2 == 0, r -> r.getInt(1) * 10, 1).apply(rs);

        assertEquals(List.of(20), rows);
        assertEquals(2, row.get());
    }
}
