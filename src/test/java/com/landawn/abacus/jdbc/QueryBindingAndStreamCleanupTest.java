package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.util.stream.Stream;

@Tag("base-test")
class QueryBindingAndStreamCleanupTest {

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedPartialBindingPreservesCallerOwnershipAndDriverFailure(final boolean typed) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException bindingFailure = new SQLException("binding");
        doThrow(bindingFailure).when(stmt).setString(3, "second");
        final PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false);

        final List<String> values = List.of("first", "second");
        final SQLException thrown = assertThrows(SQLException.class, () -> {
            if (typed) {
                query.setParametersFrom(2, values, String.class);
            } else {
                query.setParametersFrom(2, values);
            }
        });

        assertSame(bindingFailure, thrown);
        verify(stmt).setString(2, "first");
        assertFalse(query.isClosed);
        query.close();
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void collectionFailureBeforeBindingLeavesStatementWithCaller(final boolean failInSize) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);
        final IllegalStateException failure = new IllegalStateException("collection");
        final AbstractCollection<String> values = new AbstractCollection<>() {
            @Override
            public int size() {
                if (failInSize) {
                    throw failure;
                }
                return 1;
            }

            @Override
            public Iterator<String> iterator() {
                throw failure;
            }
        };

        assertSame(failure, assertThrows(IllegalStateException.class, () -> query.setParameters(values)));
        verify(stmt, never()).close();
        query.close();
        verify(stmt).close();
    }

    @Test
    void growingCollectionDoesNotBindAWrappedPosition() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);
        final AbstractCollection<String> growing = new AbstractCollection<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Iterator<String> iterator() {
                return List.of("last", "extra").iterator();
            }
        };

        assertThrows(IllegalArgumentException.class, () -> query.setParametersFrom(Integer.MAX_VALUE, growing));
        verify(stmt).setString(Integer.MAX_VALUE, "last");
        verify(stmt, never()).setString(Integer.MIN_VALUE, "extra");
        verify(stmt).close();
    }

    @Test
    void streamMappingFailurePreservesInterruptFromCloseHandler() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        final InterruptedException cleanup = new InterruptedException("cleanup");
        final IllegalStateException mapping = new IllegalStateException("mapping");
        final PreparedQuery query = new PreparedQuery(stmt).onClose(() -> throwUndeclared(cleanup));

        try {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> query.stream(row -> {
                throw mapping;
            }).toList());
            assertSame(mapping, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertSame(cleanup, assertInstanceOf(UncheckedInterruptedException.class, thrown.getSuppressed()[0]).getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void cursorClosePreservesInterruptOnExhaustionAndEarlyClose(final boolean exhaust) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final InterruptedException cleanup = new InterruptedException("cursor cleanup");
        when(stmt.executeQuery()).thenReturn(ResultSetProxy.wrap(rs, false, () -> {
            rs.close();
            throwUndeclared(cleanup);
        }));
        when(rs.next()).thenReturn(true, false);
        try (PreparedQuery query = new PreparedQuery(stmt);
             Stream<Integer> stream = query.stream(row -> 1)) {
            final Iterator<Integer> rows = Stream.iteratorWithoutCloseWarning(stream);
            assertEquals(1, rows.next());
            final UncheckedInterruptedException failure = exhaust ? assertThrows(UncheckedInterruptedException.class, rows::hasNext)
                    : assertThrows(UncheckedInterruptedException.class, stream::close);
            assertSame(cleanup, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(rs).close();
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedRowIteratorSetupClosesTheAcquiredCursorBeforeTheStatement(final boolean fatalClose) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSet cursor = ResultSetProxy.wrap(rs);
        when(stmt.executeQuery()).thenReturn(cursor);
        final IllegalStateException setup = new IllegalStateException("create row iterator");
        final Throwable cleanup = fatalClose ? new InternalError("close") : new SQLException("close");
        doThrow(cleanup).when(rs).close();
        final Jdbc.RowMapper<Integer> mapper = row -> row.getInt(1);

        // Execution succeeded, but the stream has not acquired its close handler yet.
        try (PreparedQuery query = new PreparedQuery(stmt);
             Stream<Integer> stream = query.stream(mapper);
             var jdbc = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
            jdbc.when(() -> JdbcUtil.iterate(cursor, mapper, null)).thenThrow(setup);
            final Iterator<Integer> rows = Stream.iteratorWithoutCloseWarning(stream);
            final Throwable expected = fatalClose ? cleanup : setup;
            assertSame(expected, assertThrows(expected.getClass(), rows::hasNext));
            assertEquals(List.of(fatalClose ? setup : cleanup), List.of(expected.getSuppressed()));
            assertFalse(rows.hasNext());
            final var order = inOrder(rs, stmt);
            order.verify(rs).close();
            order.verify(stmt).close();
        }
        verify(rs, never()).next();
        verify(rs).close();
        verify(stmt).close();
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }
}
