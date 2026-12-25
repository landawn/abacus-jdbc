package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class AbstractQueryAdaptedReaderTest extends TestBase {
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final PreparedQuery query = new PreparedQuery(statement);
    private final ResultSet rows = mock(ResultSet.class);
    private final ResultSetMetaData metadata = mock(ResultSetMetaData.class);

    @BeforeEach
    void configureCursor() throws SQLException {
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("a");
        when(metadata.getColumnLabel(2)).thenReturn("b");
    }

    @Test
    void emptyLongQueryDoesNotReadAPrimitiveOrConfuseNoRowsWithZero() throws SQLException {
        assertFalse(query.queryForLong().isPresent());
        verify(rows, never()).getLong(1);
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void labeledConsumerReusesMetadataWhileAdvancingTheCursor() throws SQLException {
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getInt(1)).thenReturn(5, 8);
        final List<Integer> seen = new ArrayList<>();
        query.forEach((rs, labels) -> {
            assertEquals(List.of("a", "b"), labels);
            seen.add(rs.getInt(1));
        });
        assertEquals(List.of(5, 8), seen);
        verify(rows).getMetaData();
        verify(rows).close();
    }

    @Test
    void emptyGeneratedKeyCursorNeedsNoMetadataForALabeledCollector() throws SQLException {
        when(statement.getGeneratedKeys()).thenReturn(rows);
        when(statement.executeBatch()).thenReturn(new int[] { 1 });
        assertTrue(query.batchInsert(Jdbc.BiRowMapper.TO_MAP).isEmpty());
        verify(rows, never()).getMetaData();
        verify(rows).close();
    }

    @Test
    void filteredDatasetExtractorRetainsItsOwnershipThroughBothAdapters() throws SQLException {
        final Array array = mock(Array.class);
        final SQLException failure = new SQLException("cursor close");
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBoolean(1)).thenReturn(false, true);
        when(rows.getObject(1)).thenReturn("accepted");
        when(rows.getObject(2)).thenReturn(array);
        doThrow(failure).when(rows).close();
        final var reader = Jdbc.ResultExtractor.toDataset(rs -> rs.getBoolean(1), Jdbc.RowExtractor.builder().build()).toBiResultExtractor();

        assertSame(failure, assertThrows(SQLException.class, () -> query.query(reader)));
        verify(rows).getObject(2);
        verify(array).free();
        verify(statement).close();
    }

    @Test
    void directDatasetAdapterReturnsAnEmptyDatasetForAMissingCursor() throws SQLException {
        assertEquals(0, Jdbc.BiResultExtractor.TO_DATASET.apply(null, List.of()).size());
    }

    @ParameterizedTest
    @ValueSource(strings = { "index", "label", "unfiltered" })
    void streamTransfersBothOwnedAndBorrowedCellsToTheReader(final String mode) throws SQLException {
        final Blob owned = mock(Blob.class);
        final Array loan = mock(Array.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(owned);
        final var mapper = Jdbc.BiRowMapper.builder().get("a", Jdbc.ColumnGetter.GET_BLOB).get("b", (rs, index) -> loan).to(Object[].class);
        try (var stream = switch (mode) {
            case "index" -> query.stream(rs -> true, mapper.toRowMapper());
            case "label" -> query.stream((rs, labels) -> labels.contains("a"), mapper);
            default -> query.stream(mapper);
        }) {
            final List<Object[]> result = stream.toList();
            assertEquals(1, result.size());
            assertSame(owned, result.getFirst()[0]);
            assertSame(loan, result.getFirst()[1]);
        }
        verify(rows).close();
        verify(owned, never()).free();
        verify(loan, never()).free();
    }

    @Test
    void failedCursorCloseStillClosesTheStatementIfFreeRaisesAVmError() throws SQLException {
        final Blob key = mock(Blob.class);
        final SQLException cursorFailure = new SQLException("close");
        final InternalError releaseFailure = new InternalError("release");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(key);
        doThrow(cursorFailure).when(rows).close();
        doThrow(releaseFailure).when(key).free();

        assertSame(releaseFailure, assertThrows(InternalError.class, () -> query.findFirst(Jdbc.Columns.ColumnOne.GET_BLOB)));
        assertSame(cursorFailure, releaseFailure.getSuppressed()[0]);
        final var order = inOrder(rows, key, statement);
        order.verify(rows).close();
        order.verify(key).free();
        order.verify(statement).close();
    }
}
