package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;

import javax.sql.rowset.serial.SerialBlob;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.Stream;

/**
 * The {@code RowMapper} overloads of the query methods hand the JDBC handles read by the built-in {@link ColumnOne} getters
 * ({@code GET_BLOB}, {@code GET_CLOB}, {@code GET_OBJECT}) to the query until delivery, as {@code ResultExtractor.toList(RowMapper)}
 * and {@code listAllResultSets(RowMapper)} already did. Values of a user {@code RowMapper} stay with the caller.
 */
@SuppressWarnings("deprecation")
class AbstractQueryColumnOneHandleOwnershipTest extends PreparedQueryTestSupport {

    private static final RowMapper<Object> USER_MAPPER = rs -> rs.getObject(1);

    @ParameterizedTest
    @ValueSource(strings = { "findOnlyOne", "findFirstFiltered", "list", "filteredLimited", "stream" })
    void explicitHandlersKeepTheirHandlesAndClassReadersReleaseThem(final String mode) throws SQLException {
        final RowMapper<Blob> explicit = ColumnOne.get(Type.of(Blob.class));
        final RowMapper<Blob> owned = ColumnOne.get(Blob.class);
        for (final RowMapper<Blob> mapper : List.of(explicit, owned)) {
            final Blob handle = mock(Blob.class);
            final IllegalStateException failure = new IllegalStateException("close");
            final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                throw failure;
            });
            when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(handle);
            if (mode.equals("stream")) {
                try (Stream<Blob> rows = read.stream(rs -> true, mapper)) {
                    when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                        rows.close();
                        return handle;
                    });
                    assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
                }
            } else {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                    switch (mode) {
                        case "findOnlyOne" -> read.findOnlyOne(mapper);
                        case "findFirstFiltered" -> read.findFirst(rs -> true, mapper);
                        case "list" -> read.list(mapper);
                        default -> read.list(rs -> true, mapper, 1);
                    }
                }));
            }
            verify(handle, mapper == explicit ? never() : times(1)).free();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCustomTypeCanLendAHandleToAColumnMapper() throws SQLException {
        final Type<Blob> type = mock(Type.class);
        final Blob borrowed = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(type.get(any(ResultSet.class), eq(1))).thenReturn(borrowed);
        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(ColumnOne.get(type)));
        verify(type).get(any(ResultSet.class), eq(1));
        verify(borrowed, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "limited", "filtered", "filteredLimited", "listThenApply", "listThenAccept" })
    void aLaterRowFailureReleasesHandlesReadByColumnOneGetObject(final String mode) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> list(mode, ColumnOne.GET_OBJECT)));
        verify(first).free();
        verify(mockResultSet).close();
    }

    @Test
    void aFailedCloseReleasesTheListOfBlobsReadByColumnOneGetBlob() throws SQLException {
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("close");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getBlob(1)).thenReturn(blob);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(SQLException.class, () -> query.list(ColumnOne.GET_BLOB)));
        verify(blob).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "limited", "filtered" })
    void aUserRowMapperKeepsItsHandlesOnALaterRowFailure(final String mode) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> list(mode, USER_MAPPER)));
        verify(first, never()).free();
    }

    @Test
    void aLimitedQueryChecksDeclinedBlobsAgainstAllDeliveredRows() throws SQLException {
        final SerialBlob shared = new SerialBlob(new byte[] { 1 });
        final SerialBlob equal = new SerialBlob(new byte[] { 1 });
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSet.next()).thenReturn(true, true, true);
        when(mockResultSet.getBlob(1)).thenReturn(shared, equal);
        when(mockResultSet.getBlob(2)).thenReturn(shared, shared);

        final var rows = query.list(RowMapper.toCollection(Jdbc.ColumnGetter.GET_BLOB, size -> new HashSet<>()), 2);
        assertSame(shared, rows.get(0).iterator().next());
        assertSame(equal, rows.get(1).iterator().next());
        assertEquals(1, shared.length());
        verify(mockResultSet, times(2)).next();
    }

    @Test
    void columnOneListsStillDeliverEveryMatchingRowUpToTheLimit() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString(2)).thenReturn("keep", "skip", "keep");
        when(mockResultSet.getObject(1)).thenReturn("a", "c");

        assertEquals(List.of("a", "c"), query.closeAfterExecution(false).list(rs -> "keep".equals(rs.getString(2)), ColumnOne.GET_OBJECT));

        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("x", "y", "z");
        assertEquals(List.of("x", "y"), query.list(ColumnOne.GET_OBJECT, 2));
        assertEquals(List.of(), query.list(ColumnOne.GET_OBJECT, 0));
    }

    @ParameterizedTest
    @ValueSource(strings = { "findOnlyOne", "findOnlyOneOrNull" })
    void aDuplicateRowReleasesTheBlobReadByColumnOneGetBlob(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(blob);

        assertThrows(DuplicateResultException.class, () -> {
            if (mode.equals("findOnlyOne")) {
                query.findOnlyOne(ColumnOne.GET_BLOB);
            } else {
                query.findOnlyOneOrNull(ColumnOne.GET_BLOB);
            }
        });
        verify(blob).free();
        verify(mockResultSet).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findFirst", "findFirstOrNull", "findFirstFiltered", "findFirstOrNullFiltered", "findOnlyOne" })
    void aFailedCloseReleasesTheSingleHandleReadByColumnOneGetObject(final String mode) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("close");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(SQLException.class, () -> findSingle(mode, ColumnOne.GET_OBJECT)));
        verify(handle).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findFirst", "findFirstOrNullFiltered", "findOnlyOne" })
    void aUserRowMapperKeepsItsSingleHandleOnAFailedClose(final String mode) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("close");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(SQLException.class, () -> findSingle(mode, USER_MAPPER)));
        verify(handle, never()).free();
    }

    @Test
    void singleRowReadsStillDeliverTheValueAndSkipFilteredRows() throws SQLException {
        query.closeAfterExecution(false);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(2)).thenReturn("skip", "keep");
        when(mockResultSet.getObject(1)).thenReturn("second");
        assertEquals("second", query.findFirstOrNull(rs -> "keep".equals(rs.getString(2)), ColumnOne.GET_OBJECT));

        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("only");
        assertEquals("only", query.findOnlyOne(ColumnOne.GET_OBJECT).get());

        when(mockResultSet.next()).thenReturn(false);
        assertNull(query.findFirstOrNull(ColumnOne.GET_OBJECT));
        assertNull(query.findOnlyOneOrNull(USER_MAPPER));

        // A null mapped value is still rejected after the row was found.
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(null);
        assertThrows(NullPointerException.class, () -> query.findFirstOrNull(ColumnOne.GET_OBJECT));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aDeferredQueryCloseFailureReleasesTheStreamedHandleReadByColumnOneGetObject(final boolean filtered) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final IllegalStateException failure = new IllegalStateException("query close");
        when(mockResultSet.next()).thenReturn(true, false);
        final PreparedQuery streamed = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);

        try (Stream<Object> rows = filtered ? streamed.stream(rs -> true, ColumnOne.GET_OBJECT) : streamed.stream(ColumnOne.GET_OBJECT)) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                // The query can only run its close handler once this getter has returned.
                rows.close();
                return handle;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
        }
        verify(mockResultSet).close();
        verify(handle).free();
    }

    @Test
    void streamingDatasetsThroughTheBiExtractorReadsTheColumnLabelsOnce() throws SQLException {
        when(mockStmt.execute()).thenReturn(true);
        when(mockStmt.getMoreResults()).thenReturn(false);
        when(mockStmt.getUpdateCount()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("v");

        try (Stream<Dataset> datasets = query.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET)) {
            final List<Dataset> all = datasets.toList();
            assertEquals(1, all.size());
            assertEquals(List.of("name"), all.get(0).columnNames());
        }
        // TO_DATASET reads its own metadata; the column labels of the BiResultExtractor contract were read and discarded.
        verify(mockResultSet, times(1)).getMetaData();
    }

    private List<?> list(final String mode, final RowMapper<Object> mapper) throws SQLException {
        return switch (mode) {
            case "list" -> query.list(mapper);
            case "limited" -> query.list(mapper, 10);
            case "filtered" -> query.list(rs -> true, mapper);
            case "filteredLimited" -> query.list(rs -> true, mapper, 10);
            case "listThenApply" -> query.listThenApply(mapper, rows -> rows);
            case "listThenAccept" -> {
                query.listThenAccept(mapper, rows -> {
                });
                yield null;
            }
            default -> throw new AssertionError(mode);
        };
    }

    private Object findSingle(final String mode, final RowMapper<Object> mapper) throws SQLException {
        return switch (mode) {
            case "findFirst" -> query.findFirst(mapper);
            case "findFirstOrNull" -> query.findFirstOrNull(mapper);
            case "findFirstFiltered" -> query.findFirst(rs -> true, mapper);
            case "findFirstOrNullFiltered" -> query.findFirstOrNull(rs -> true, mapper);
            case "findOnlyOne" -> query.findOnlyOne(mapper);
            default -> throw new AssertionError(mode);
        };
    }
}
