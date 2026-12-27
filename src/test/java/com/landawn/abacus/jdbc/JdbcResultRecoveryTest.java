package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Array;
import java.sql.Blob;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.util.Seid;

class JdbcResultRecoveryTest extends TestBase {
    @Test
    void discardedScalarRowsReleaseOnlyHandlesThatWereNeitherBorrowedNorReturned() throws SQLException {
        final Blob borrowed = mock(Blob.class);
        final Blob returned = mock(Blob.class);
        final Blob dropped = mock(Blob.class);
        final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(null);
        cleanup.borrowRow(borrowed);
        cleanup.discardRow(borrowed, ResultShape.CELLS);
        cleanup.discard(null);
        cleanup.discardRow(dropped, ResultShape.CELLS);
        cleanup.discardRow(returned, ResultShape.CELLS);
        cleanup.finishRead(List.of(returned), null, ResultShape.ROWS, null);

        verify(dropped).free();
        verify(borrowed, never()).free();
        verify(returned, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aFreshIteratorReleasesLaterHandlesAfterATransientFailure(final boolean nested) throws SQLException {
        final Blob first = mock(Blob.class);
        final SQLXML last = mock(SQLXML.class);
        final SQLException primary = new SQLException("read failed");
        final RuntimeException unavailable = new IllegalStateException("unreadable item");
        final List<?> partial = new AbstractList<>() {
            private boolean failed;

            @Override
            public Object get(final int index) {
                if (index == 1 && !failed) {
                    failed = true;
                    throw unavailable;
                }
                final Object handle = index == 0 ? first : last;
                return nested ? new Object[] { handle } : handle;
            }

            @Override
            public int size() {
                return 2;
            }
        };

        // Both scans reach the first handle, but only the retry reaches the last one.
        JdbcUtil.releaseUndeliveredOutputs(List.of(), primary, partial, nested ? ResultShape.ROWS : ResultShape.CELLS);
        verify(first).free();
        verify(last).free();
        assertArrayEquals(new Throwable[] { unavailable }, primary.getSuppressed());
    }

    @Test
    void linkedListRecoveryUsesSequentialAccessAndContinuesAfterAVisitorFailure() {
        final List<Integer> cells = new LinkedList<>(List.of(1, 2, 3)) {
            @Override
            public Integer get(final int index) {
                throw new AssertionError("LinkedList recovery must not use indexed access");
            }
        };
        final List<Object> visited = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();
        final RuntimeException badCell = new IllegalStateException("bad cell");
        assertTrue(JdbcUtil.recoverRowCells(cells, ResultShape.CELLS, cell -> {
            if (cell.equals(2)) {
                throw badCell;
            }
            visited.add(cell);
        }, ignored -> {
            throw new AssertionError("expected scalar cells");
        }, failures::add));
        assertEquals(List.of(1, 3), visited);
        assertEquals(List.of(badCell), failures);
    }

    @Test
    void brokenMapViewFallsBackToEntriesAndProtectsBorrowedHandles() throws SQLException {
        final Blob borrowed = mock(Blob.class);
        final Array owned = mock(Array.class);
        final RuntimeException brokenView = new IllegalStateException("values unavailable");
        final Map<String, Object> row = new LinkedHashMap<>() {
            @Override
            public Collection<Object> values() {
                throw brokenView;
            }
        };
        row.put("borrowed", borrowed);
        row.put("owned", owned);
        final SQLException failure = new SQLException("mapping");
        final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(failure);
        cleanup.borrowHandle(borrowed);
        cleanup.releaseResult(row, ResultShape.CELLS);
        assertArrayEquals(new Throwable[] { brokenView }, failure.getSuppressed());
        verify(borrowed, never()).free();
        verify(owned).free();
    }

    @Test
    void recoveryFailureIsSuppressedWithoutAbandoningTheFollowingRow() throws SQLException {
        final RuntimeException first = new IllegalStateException("iterator");
        final RuntimeException retry = new IllegalStateException("second iterator");
        final List<Object> broken = new ArrayList<>() {
            private int attempts;

            @Override
            public Iterator<Object> iterator() {
                throw attempts++ == 0 ? first : retry;
            }
        };
        final SQLException failure = new SQLException("query");
        final Blob blob = mock(Blob.class);
        JdbcUtil.releaseUndeliveredOutputs(List.of(), failure, List.of(broken, List.of(blob)), ResultShape.ROWS);
        assertArrayEquals(new Throwable[] { first, retry }, failure.getSuppressed());
        verify(blob).free();
    }

    @Test
    void compositeIdAndOutputParameterSharingAHandleReleaseItOnce() throws SQLException {
        final Blob blob = mock(Blob.class);
        final Array array = mock(Array.class);
        final Seid id = Seid.of("document");
        id.set("content", blob);
        id.set("tags", array);
        final SQLException failure = new SQLException("close");
        JdbcUtil.releaseUndeliveredOutputs(List.of(blob), failure, id, ResultShape.CELLS);
        verify(blob).free();
        verify(array).free();
        assertEquals(0, failure.getSuppressed().length);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void recoveryIsolatesIndividualFailuresForBothKindsOfKeyedRow(final boolean entityId) {
        final Seid id = Seid.of("document");
        id.set("first", 1);
        id.set("last", 2);
        final List<Integer> visited = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();
        final RuntimeException broken = new IllegalStateException("bad cell");
        assertTrue(JdbcUtil.recoverRowCells(entityId ? id : Map.of("first", 1, "last", 2), ResultShape.CELLS, value -> {
            if (visited.isEmpty()) {
                visited.add((Integer) value);
                throw broken;
            }
            visited.add((Integer) value);
        }, ignored -> {
            throw new AssertionError("expected scalar cells");
        }, failures::add));
        assertEquals(2, visited.size());
        assertTrue(visited.containsAll(List.of(1, 2)));
        assertEquals(List.of(broken), failures);
    }

    @Test
    void recoveryRespectsOpaqueScalarsAndPropagatesFatalFailures() {
        final List<Throwable> failures = new ArrayList<>();
        final List<Object> visited = new ArrayList<>();
        assertFalse(JdbcUtil.recoverRowCells(List.of("opaque"), ResultShape.COLUMN, visited::add, visited::add, failures::add));
        assertFalse(JdbcUtil.recoverRowCells("opaque", ResultShape.CELLS, visited::add, visited::add, failures::add));
        assertTrue(visited.isEmpty());

        final InternalError fatal = new InternalError("fatal");
        assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.recoverRowCells(List.of("a", "b"), ResultShape.CELLS, value -> {
            visited.add(value);
            throw fatal;
        }, visited::add, failures::add)));
        assertEquals(List.of("a"), visited);
        assertTrue(failures.isEmpty());
    }
}
