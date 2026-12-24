package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.stream.Stream;

/** A page that fails or stops the stream while it is checked for emptiness is never delivered: its JDBC handles are freed once. */
class JdbcUtilUndeliveredPageReleaseTest extends JdbcUtilTestSupport {

    private final Array handle = mock(Array.class);

    @BeforeEach
    void oneRowWithAnArray() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("tags");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
    }

    @Test
    void failedEmptinessCheckFreesThePageAndStaysPrimary() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("isEmpty");
        final SQLException freeFailure = new SQLException("free");
        doThrow(freeFailure).when(handle).free();

        try (Stream<Collection<Object>> pages = pages(() -> {
            throw failure;
        })) {
            final Iterator<Collection<Object>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertSame(failure, assertThrows(IllegalStateException.class, iterator::hasNext));
            assertSame(freeFailure, failure.getSuppressed()[0]);
            assertFalse(iterator.hasNext());
        }

        verify(handle, times(1)).free();
        verify(mockPreparedStatement, times(1)).executeQuery();
    }

    @Test
    void closingTheStreamDuringTheEmptinessCheckFreesThePage() throws SQLException {
        final AtomicReference<Stream<Collection<Object>>> current = new AtomicReference<>();

        try (Stream<Collection<Object>> pages = pages(() -> {
            current.get().close();
            return false;
        })) {
            current.set(pages);
            assertFalse(Stream.iteratorWithoutCloseWarning(pages).hasNext());
        }

        verify(handle, times(1)).free();
    }

    @Test
    void deliveredPageKeepsItsHandle() throws SQLException {
        try (Stream<Collection<Object>> pages = pages(() -> false)) {
            final Iterator<Collection<Object>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertTrue(iterator.hasNext());
            assertSame(handle, ((Object[]) iterator.next().iterator().next())[0]);
        }

        verify(handle, never()).free();
    }

    private Stream<Collection<Object>> pages(final BooleanSupplier isEmpty) {
        final Collection<Object> rows = new ArrayList<>() {
            @Override
            public boolean isEmpty() {
                return isEmpty.getAsBoolean();
            }
        };

        return JdbcUtil.queryByPage(mockDataSource, "SELECT tags FROM items LIMIT 1", 1, (query, previous) -> {
        }, Jdbc.collectionCollector(Jdbc.BiRowMapper.TO_ARRAY, rows));
    }
}
