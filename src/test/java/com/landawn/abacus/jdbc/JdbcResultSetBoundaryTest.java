package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.Stream;

@Tag("base-test")
class JdbcResultSetBoundaryTest {
    @Test
    void offsetPastEndDoesNotAdvanceAnExhaustedForwardOnlyCursor() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(metadata.getColumnLabel(2)).thenReturn("id");
        when(rs.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(rs.next()).thenReturn(true, false).thenThrow(new SQLException("Cursor already exhausted"));

        final Dataset result = JdbcUtil.extractData(rs, 2, 1, true);

        assertEquals(0, result.size());
        assertEquals(List.of("id", "id_2"), result.columnNames());
        verify(rs).close();
    }

    @Test
    void missingColumnDoesNotBecomeANegativeIndexOnTheNextRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, true, false);

        try (Stream<Object> stream = JdbcUtil.stream(rs, "missing")) {
            final var iterator = stream.iterator();
            assertThrows(IllegalArgumentException.class, iterator::next);
            assertThrows(IllegalArgumentException.class, iterator::next);
            verify(rs, never()).getObject(-1);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void missingMetadataPreservesTheDateByIndexAndByLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Date date = Date.valueOf("2026-10-21");
        when(rs.getObject(1)).thenReturn(date);
        when(rs.getObject("created")).thenReturn(date);
        when(rs.findColumn("created")).thenReturn(1).thenThrow(new SQLException("No label lookup"));

        assertSame(date, JdbcUtil.getColumnValue(rs, 1));
        assertSame(date, JdbcUtil.getColumnValue(rs, "created"));
        assertSame(date, JdbcUtil.getColumnValue(rs, "created"));
    }

    @Test
    void indexBuildersReportAllMissingIndexesAndCanRetryWithAWiderLayout() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1, 1, 130);
        final Jdbc.ColumnGetter<Integer> byIndex = (row, index) -> index;
        final Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder(byIndex).getInt(130).getInt(2).toArray();
        final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.builder(byIndex).getInt(130).getInt(2).build();
        final Object[] row = new Object[130];

        assertTrue(assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs)).getMessage().contains("[2, 130]"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> extractor.accept(rs, row)).getMessage().contains("[2, 130]"));
        extractor.accept(rs, row);
        assertArrayEquals(row, mapper.apply(rs));
        assertEquals(1, row[0]);
        assertEquals(0, row[1]);
        assertEquals(129, row[128]);
        assertEquals(0, row[129]);
    }
}
