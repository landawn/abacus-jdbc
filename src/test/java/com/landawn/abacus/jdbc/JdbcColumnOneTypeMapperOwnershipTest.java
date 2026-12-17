package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * Class-based readers transfer undelivered handles to the list extractor for cleanup. Explicit type handlers
 * keep responsibility for the handles they supply.
 */
class JdbcColumnOneTypeMapperOwnershipTest extends TestBase {

    @Test
    void blobMapperListReleasesEarlierHandlesOnALaterFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Blob first = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getBlob(1)).thenReturn(first).thenThrow(failure);

        final Jdbc.ResultExtractor<List<Blob>> extractor = Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.get(Blob.class));

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(first).free();
    }

    @Test
    void clobMapperFilteredListReleasesEarlierHandlesOnALaterFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Clob first = mock(Clob.class);
        final SQLException failure = new SQLException("cursor");
        when(rs.next()).thenReturn(true).thenThrow(failure);
        when(rs.getClob(1)).thenReturn(first);

        final Jdbc.ResultExtractor<List<Clob>> extractor = Jdbc.ResultExtractor.toList(cursor -> true, Jdbc.Columns.ColumnOne.get(Clob.class));

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(first).free();
    }

    @Test
    void objectMapperListReleasesARawArrayOnALaterFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getObject(1)).thenReturn(first).thenThrow(failure);

        final Jdbc.ResultExtractor<List<Object>> extractor = Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.get(Object.class));

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(first).free();
        // Row callbacks need no labels.
        verify(rs, never()).getMetaData();
    }

    @Test
    void anExplicitHandlerRetainsItsHandleWhenTheCursorFails() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Blob borrowed = mock(Blob.class);
        when(rs.next()).thenReturn(true).thenThrow(new SQLException("cursor"));
        when(rs.getBlob(1)).thenReturn(borrowed);
        final var mapper = Jdbc.Columns.ColumnOne.get(com.landawn.abacus.type.Type.of(Blob.class));
        assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toList(mapper).apply(rs));
        verify(rs).getBlob(1);
        verify(borrowed, never()).free();
    }

    @Test
    void aSuccessfulListDeliversTheHandlesUnfreed() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Blob first = mock(Blob.class);
        final Blob second = mock(Blob.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getBlob(1)).thenReturn(first, second);

        assertEquals(List.of(first, second), Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.get(Blob.class)).apply(rs));
        verify(first, never()).free();
        verify(second, never()).free();
    }

    @Test
    void repeatedLookupsShareTheMarkedMapperAndStandardTypesKeepTheirConstants() {
        final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.get(Blob.class);

        assertSame(mapper, Jdbc.Columns.ColumnOne.get(Blob.class));
        assertSame(Jdbc.Columns.ColumnOne.GET_STRING, Jdbc.Columns.ColumnOne.get(String.class));
        // The list holds one owned value per row, like the list of GET_BLOB.
        assertSame(Jdbc.ResultShape.CELLS, Jdbc.ResultShape.forExtractor(Jdbc.ResultExtractor.toList(mapper), false));
    }
}
