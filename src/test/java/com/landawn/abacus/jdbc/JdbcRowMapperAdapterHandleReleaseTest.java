package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.stream.Stream;

/**
 * {@code BiRowMapper.toRowMapper()} and {@code RowMapper.toBiRowMapper()} keep the collection-wide cleanup of a built-in
 * collecting mapper: a list releases the handles of completed rows when a later row fails. The plain adapters lost it.
 * A single-column mapper that hands its handle to the query ({@code ColumnOne.GET_BLOB}, {@code BiRowMapper.to(Blob.class)})
 * keeps that ownership through either adapter.
 */
@SuppressWarnings("deprecation")
class JdbcRowMapperAdapterHandleReleaseTest extends PreparedQueryTestSupport {

    @Test
    void toRowMapperOfToArrayReleasesCompletedRowsOnALaterFailure() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> query.list(BiRowMapper.TO_ARRAY.toRowMapper())));
        verify(first).free();
    }

    @Test
    void toBiRowMapperOfAGetterListReleasesCompletedRowsOnALaterFailure() throws SQLException {
        final Blob first = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(first).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> query.list(RowMapper.toList(ColumnGetter.GET_BLOB).toBiRowMapper())));
        verify(first).free();
    }

    // The second cursor advance fails after the first row was mapped. Returns how often the first row's Blob was freed.
    private static long freesAfterAFailedAdvance(final Throwables.Function<PreparedQuery, ?, SQLException> read) throws SQLException {
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("advance");
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("data");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(rs.next()).thenReturn(true).thenThrow(failure);
        when(rs.getBlob(1)).thenReturn(blob);
        when(rs.getObject(1)).thenReturn(blob);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.executeQuery()).thenReturn(rs);

        // A stream reports the failure as UncheckedSQLException.
        final Exception thrown = assertThrows(Exception.class, () -> read.apply(new PreparedQuery(stmt)));
        assertSame(failure, thrown instanceof SQLException ? thrown : thrown.getCause());
        return mockingDetails(blob).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().equals("free")).count();
    }

    private static Object readRows(final PreparedQuery read, final String mode, final RowMapper<?> mapper) throws SQLException {
        return switch (mode) {
            case "findOnlyOne" -> read.findOnlyOne(mapper);
            case "list" -> read.list(mapper);
            default -> {
                try (Stream<?> rows = read.stream(mapper)) {
                    yield rows.toList();
                }
            }
        };
    }

    private static Object readRows(final PreparedQuery read, final String mode, final BiRowMapper<?> mapper) throws SQLException {
        return switch (mode) {
            case "findOnlyOne" -> read.findOnlyOne(mapper);
            case "list" -> read.list(mapper);
            default -> {
                try (Stream<?> rows = read.stream(mapper)) {
                    yield rows.toList();
                }
            }
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "findOnlyOne", "list", "stream" })
    void toBiRowMapperOfAnOwnedColumnMapperReleasesLikeTheOriginal(final String mode) throws SQLException {
        final long original = freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB));
        if (!mode.equals("stream")) {
            assertEquals(1, original);
        }
        assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB.toBiRowMapper())));
        assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.<Blob> get(Blob.class).toBiRowMapper())));
    }

    @ParameterizedTest
    @ValueSource(strings = { "findOnlyOne", "list", "stream" })
    void toRowMapperOfASingleColumnBiRowMapperReleasesLikeTheOriginal(final String mode) throws SQLException {
        final long original = freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.to(Blob.class)));
        if (!mode.equals("stream")) {
            assertEquals(1, original);
        }
        assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.to(Blob.class).toRowMapper())));
        assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, BiRowMapper.builder().to(Blob.class).toRowMapper())));
        // Round trip through both adapters.
        assertEquals(original, freesAfterAFailedAdvance(read -> readRows(read, mode, ColumnOne.GET_BLOB.toBiRowMapper().toRowMapper())));
    }

    @Test
    void adaptersOfAnExplicitTypeMapperDoNotTakeTheHandle() throws SQLException {
        // ColumnOne.get(Type) may return a borrowed handle; neither the original nor its adapter frees it.
        final RowMapper<Blob> lent = ColumnOne.get(com.landawn.abacus.type.Type.<Blob> of(Blob.class));
        assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent)));
        assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent.toBiRowMapper())));
        assertEquals(0, freesAfterAFailedAdvance(read -> read.findOnlyOne(lent.toBiRowMapper().toRowMapper())));
    }

    @Test
    void toRowMapperOfAMixedScalarMapperKeepsBorrowedHandlesOnALaterFailure() throws SQLException {
        final Blob lent = mock(Blob.class);
        final SQLException failure = new SQLException("advance");
        when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
        when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
        final BiRowMapper<Blob> mixed = BiRowMapper.builder().get("name", (rs, columnIndex) -> lent).to(Blob.class);

        assertSame(failure, assertThrows(SQLException.class, () -> query.list(mixed.toRowMapper())));
        verify(lent, never()).free();
    }
}
