package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.Stream;

class JdbcPageIteratorLifecycleTest extends JdbcUtilTestSupport {
    @Test
    void closingAnUnusedPageStreamPreventsConnectionAcquisition() throws SQLException {
        final Iterator<List<Integer>> iterator;
        try (Stream<List<Integer>> pages = pages()) {
            iterator = Stream.iteratorWithoutCloseWarning(pages);
        }

        assertFalse(iterator.hasNext());
        assertThrows(NoSuchElementException.class, iterator::next);
        verify(mockDataSource, never()).getConnection();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closeDiscardsPrefetchedPagesAndPreventsRestartingTheQuery(final boolean consume) throws SQLException {
        final Iterator<List<Integer>> iterator;
        try (Stream<List<Integer>> pages = pages()) {
            iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertTrue(iterator.hasNext());
            assertTrue(iterator.hasNext());
            verify(mockPreparedStatement).close();
            if (consume) {
                assertEquals(List.of(1), iterator.next());
            }
        }

        assertThrows(NoSuchElementException.class, iterator::next);
        assertFalse(iterator.hasNext());
        verify(mockPreparedStatement).executeQuery();
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "prepare", "fetchSize", "parameters" })
    void closingBeforeExecutionStopsThePageAndReleasesTheQuery(final String phase) throws SQLException {
        final AtomicReference<Stream<List<Integer>>> current = new AtomicReference<>();
        final String sql = "SELECT id FROM items WHERE id > ? LIMIT 1";
        if ("prepare".equals(phase)) {
            when(mockConnection.prepareStatement(sql)).thenAnswer(invocation -> {
                current.get().close();
                return mockPreparedStatement;
            });
        } else if ("fetchSize".equals(phase)) {
            when(mockPreparedStatement.getFetchSize()).thenAnswer(invocation -> {
                current.get().close();
                return 0;
            });
        }

        try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(mockDataSource, sql, 1, (query, previous) -> {
            query.closeAfterExecution(false).setInt(1, 0);
            current.get().close();
        }, rows -> List.of(1))) {
            current.set(pages);
            final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }

        verify(mockPreparedStatement, "parameters".equals(phase) ? times(1) : never()).setInt(1, 0);
        verify(mockPreparedStatement, never()).executeQuery();
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void closeDuringExtractionDiscardsThePageAndReleasesTheQuery() throws SQLException {
        final List<Integer> discarded = mock(List.class);
        final AtomicReference<Stream<List<Integer>>> current = new AtomicReference<>();
        try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(mockDataSource, "SELECT id FROM items LIMIT 1", 1, (query, previous) -> {
        }, rows -> {
            current.get().close();
            return discarded;
        })) {
            current.set(pages);
            final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }

        verifyNoInteractions(discarded);
        verify(mockPreparedStatement).executeQuery();
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void closingWhileCheckingEmptinessCannotPublishThePage() {
        final AtomicReference<Stream<Iterable<Integer>>> current = new AtomicReference<>();
        final Iterable<Integer> page = () -> {
            current.get().close();
            return List.of(1).iterator();
        };
        try (Stream<Iterable<Integer>> pages = JdbcUtil.queryByPage(mockDataSource, "SELECT id FROM items LIMIT 1", 1, (query, previous) -> {
        }, rows -> page)) {
            current.set(pages);
            final Iterator<Iterable<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }
    }

    @Test
    void aFailedPageCannotRestartIterationAtTheFirstPage() throws SQLException {
        final SQLException failure = new SQLException("page two");
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet).thenThrow(failure);
        try (Stream<List<Integer>> pages = pages()) {
            final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertEquals(List.of(1), iterator.next());
            assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }

        verify(mockPreparedStatement).setInt(1, 0);
        verify(mockPreparedStatement).setInt(1, 1);
        verify(mockPreparedStatement, times(2)).close();
    }

    private Stream<List<Integer>> pages() {
        return JdbcUtil.queryByPage(mockDataSource, "SELECT id FROM items WHERE id > ? ORDER BY id LIMIT 1", 1,
                (query, previous) -> query.setInt(1, previous == null ? 0 : previous.getFirst()), rows -> List.of(1));
    }
}
