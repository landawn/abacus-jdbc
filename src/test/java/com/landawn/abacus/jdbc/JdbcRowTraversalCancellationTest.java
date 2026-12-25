package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.stream.ObjIteratorEx;

class JdbcRowTraversalCancellationTest extends TestBase {
    private final ResultSet rs = mock(ResultSet.class);

    @Test
    void missingResultSetProducesAnEmptyDatasetWithoutPollingCancellation() throws SQLException {
        final var dataset = JdbcUtil.extractDataUnlessCancelled(null, () -> {
            throw new AssertionError("No cursor to traverse");
        });
        assertTrue(dataset.columnNames().isEmpty());
        assertEquals(0, dataset.size());
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "label", "name" })
    void cancellationInsideMetadataLookupStopsBeforeTheNextDriverCall(final String step) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getMetaData()).thenReturn(metadata);
        final ObjIteratorEx<String> rows = JdbcUtil.iterate(rs, (row, labels) -> {
            throw new AssertionError("Filter saw incomplete labels");
        }, (row, labels) -> row.getString(1));
        when(metadata.getColumnCount()).thenAnswer(call -> {
            if ("count".equals(step)) {
                JdbcUtil.cancelRows(rows);
            }
            return 2;
        });
        when(metadata.getColumnLabel(1)).thenAnswer(call -> {
            if ("label".equals(step)) {
                JdbcUtil.cancelRows(rows);
            }
            return "";
        });
        when(metadata.getColumnName(1)).thenAnswer(call -> {
            JdbcUtil.cancelRows(rows);
            return "id";
        });

        assertFalse(rows.hasNext());
        assertThrows(NoSuchElementException.class, rows::next);
        if ("count".equals(step)) {
            verify(metadata, never()).getColumnLabel(1);
        }
        if ("name".equals(step)) {
            verify(metadata).getColumnName(1);
        } else {
            verify(metadata, never()).getColumnName(1);
        }
        verify(metadata, never()).getColumnLabel(2);
        verify(rs, never()).getString(1);
        verify(rs).next();
    }

    @ParameterizedTest
    @ValueSource(strings = { "hasNext", "advance", "count", "next" })
    void cancellationDropsLookaheadWithoutTakingOwnershipOfTheCursor(final String operation) throws SQLException {
        final AtomicInteger closes = new AtomicInteger();
        final ObjIteratorEx<String> rows = JdbcUtil.iterate(rs, row -> row.getString(1), closes::incrementAndGet);
        when(rs.next()).thenReturn(true, true, false);
        assertTrue(rows.hasNext());
        JdbcUtil.cancelRows(rows);
        switch (operation) {
            case "hasNext" -> assertFalse(rows.hasNext());
            case "advance" -> rows.advance(1);
            case "count" -> assertEquals(0, rows.count());
            case "next" -> assertThrows(NoSuchElementException.class, rows::next);
            default -> throw new AssertionError(operation);
        }
        assertFalse(rows.hasNext());
        assertEquals(0, closes.get());
        rows.closeResource();
        rows.closeResource();
        assertEquals(1, closes.get());
        verify(rs).next();
        verify(rs, never()).getString(1);
        verify(rs, never()).close();
    }

    @Test
    void discardingOnlyConsumesAnAlreadyAcceptedRow() throws SQLException {
        final AtomicInteger position = new AtomicInteger();
        when(rs.next()).thenAnswer(call -> position.incrementAndGet() <= 4);
        final ObjIteratorEx<Integer> rows = JdbcUtil.iterate(rs, row -> position.get() % 2 == 0, row -> position.get(), null);
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
        assertEquals(0, position.get());
        assertTrue(rows.hasNext());
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, false)); // A custom mapper must still run.
        assertTrue(JdbcUtil.discardPrefetchedRow(rows, true));
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
        assertEquals(2, position.get());
        assertEquals(4, rows.next());
        assertFalse(rows.hasNext());
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
    }
}
