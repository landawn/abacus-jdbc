package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

/**
 * A query stream closed from another thread while its traversal is inside a driver call must still release the statement,
 * result set and connection: the close is left to the traversal, which must perform it, and a later call must perform it if
 * the traversal did not.
 */
@Tag("2025")
class QueryStreamCrossThreadCloseTest {

    private static void closeOnAnotherThread(final Stream<?> stream) throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread closer = new Thread(() -> {
            try {
                stream.close();
            } catch (final Throwable e) {
                failure.set(e);
            }
        }, "query-stream-closer");
        closer.start();
        closer.join();
        assertNull(failure.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closeFromAnotherThreadDuringMappingIsCompletedWhenTheDriverCallReturns(final boolean allResults) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);

        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Integer> stream = allResults ? query.streamAllResultSets(rs -> rs.next() ? rs.getInt(1) : null) : query.stream(rs -> rs.getInt(1))) {
            when(rows.getInt(1)).thenAnswer(invocation -> {
                closeOnAnotherThread(stream);
                // The traversal is still inside the driver: the closing thread must leave the cursor to it.
                verify(rows, never()).close();
                verify(statement, never()).close();
                return 42;
            });

            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertEquals(42, iterator.next());
            verify(rows).close();
            verify(statement).close();
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closeFromAnotherThreadDuringExecutionIsCompletedWhenTheDriverCallReturns(final boolean allResults) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);

        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Integer> stream = allResults ? query.streamAllResultSets(rs -> 1) : query.stream(rs -> 1)) {
            if (allResults) {
                when(statement.execute()).thenAnswer(invocation -> {
                    closeOnAnotherThread(stream);
                    verify(statement, never()).close();
                    return true;
                });
            } else {
                when(statement.executeQuery()).thenAnswer(invocation -> {
                    closeOnAnotherThread(stream);
                    verify(statement, never()).close();
                    return rows;
                });
            }

            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertFalse(iterator.hasNext());
            verify(rows).close();
            verify(rows, never()).next();
            verify(statement).close();
            assertThrows(NoSuchElementException.class, iterator::next);
        }
    }

    // A close from another thread used to be lost when it saw a stale "traversal in progress" flag while the traversal read a
    // stale iterator and returned: the close was left to a traversal that had finished, and a later call returned without
    // closing the source, whose close handlers (result set, statement, connection) then never ran. Reproduce the outcome of
    // that interleaving directly: the close is deferred to a traversal that does not perform it.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aCloseLeftToAFinishedTraversalIsPerformedByTheNextCall(final boolean directNext) throws Exception {
        final AtomicInteger sourceCloses = new AtomicInteger();
        final ObjIteratorEx<Integer> traversal = newQueryIterator();
        final Stream<Integer> stream = wrap(traversal, Stream.of(1, 2, 3).onClose(sourceCloses::incrementAndGet));

        setTraversing(traversal, true);
        stream.close();
        setTraversing(traversal, false);
        assertEquals(0, sourceCloses.get(), "a close during a traversal is left to the traversal");

        if (directNext) {
            assertThrows(NoSuchElementException.class, traversal::next);
        } else {
            assertFalse(traversal.hasNext());
        }
        assertEquals(1, sourceCloses.get());

        assertFalse(traversal.hasNext());
        assertThrows(NoSuchElementException.class, traversal::next);
        assertEquals(1, sourceCloses.get());
    }

    @Test
    void aCallFromInsideTheTraversalAfterTheCloseKeepsThePhysicalCloseDeferred() throws Exception {
        final AtomicInteger sourceCloses = new AtomicInteger();
        final AtomicReference<ObjIteratorEx<Integer>> self = new AtomicReference<>();
        final AtomicReference<Stream<Integer>> outer = new AtomicReference<>();
        final ObjIteratorEx<Integer> traversal = newQueryIterator();
        self.set(traversal);
        final Stream<Integer> source = Stream.of(1, 2).map(value -> {
            outer.get().close();
            // A callback that asks the closed stream for more rows must not close the source under the running driver call.
            assertFalse(self.get().hasNext());
            assertEquals(0, sourceCloses.get());
            return value * 10;
        }).onClose(sourceCloses::incrementAndGet);
        outer.set(wrap(traversal, source));

        assertEquals(10, traversal.next());
        assertEquals(1, sourceCloses.get());
        assertFalse(traversal.hasNext());
        assertEquals(1, sourceCloses.get());
    }

    @SuppressWarnings("unchecked")
    private static ObjIteratorEx<Integer> newQueryIterator() throws Exception {
        final Class<?> cls = Class.forName(AbstractQuery.class.getName() + "$QueryIterator");
        final Constructor<?> constructor = cls.getDeclaredConstructor(Jdbc.ResultShape.class, AbstractQuery.class);
        constructor.setAccessible(true);
        // The synthetic stream supplies plain integers and has no originating DAO query.
        return (ObjIteratorEx<Integer>) constructor.newInstance(Jdbc.ResultShape.OTHER, null);
    }

    @SuppressWarnings("unchecked")
    private static Stream<Integer> wrap(final ObjIteratorEx<Integer> traversal, final Stream<Integer> source) throws Exception {
        final Method wrap = traversal.getClass().getDeclaredMethod("wrap", Stream.class);
        wrap.setAccessible(true);
        return (Stream<Integer>) wrap.invoke(traversal, source);
    }

    private static void setTraversing(final ObjIteratorEx<Integer> traversal, final boolean value) throws Exception {
        final Field traversingThread = traversal.getClass().getDeclaredField("traversingThread");
        traversingThread.setAccessible(true);
        traversingThread.set(traversal, value ? new Thread("query-stream-traversal") : null);
    }
}
