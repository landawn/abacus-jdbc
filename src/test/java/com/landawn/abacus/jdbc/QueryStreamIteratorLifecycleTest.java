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
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.Stream;

@Tag("2025")
class QueryStreamIteratorLifecycleTest {
    @ParameterizedTest
    @CsvSource({ "false,metadata", "false,count", "false,label", "false,name", "true,metadata", "true,count", "true,label", "true,name" })
    void closingDuringLabelDiscoveryStopsBeforeTheNextMetadataCall(final boolean multiple, final String stage) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.executeQuery()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Integer> stream = multiple ? query.streamAllResultSets((row, labels) -> row.getInt(1)) : query.stream((row, labels) -> row.getInt(1))) {
            switch (stage) {
                case "metadata" -> when(rows.getMetaData()).thenAnswer(invocation -> {
                    stream.close();
                    return metadata;
                });
                case "count" -> when(metadata.getColumnCount()).thenAnswer(invocation -> {
                    stream.close();
                    return 2;
                });
                case "label" -> when(metadata.getColumnLabel(1)).thenAnswer(invocation -> {
                    stream.close();
                    return "";
                });
                case "name" -> when(metadata.getColumnName(1)).thenAnswer(invocation -> {
                    stream.close();
                    return "id";
                });
                default -> throw new AssertionError(stage);
            }
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(metadata, times(stage.equals("metadata") ? 0 : 1)).getColumnCount();
            verify(metadata, times(stage.equals("metadata") || stage.equals("count") ? 0 : 1)).getColumnLabel(1);
            verify(metadata, times(stage.equals("name") ? 1 : 0)).getColumnName(1);
            verify(metadata, never()).getColumnLabel(2);
            verify(rows, never()).getInt(1);
            verify(rows).close();
            verify(statement).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void iteratorCannotStartExecutionAfterItsStreamCloses(final boolean allResults) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.getUpdateCount()).thenReturn(-1);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false)) {
            final Iterator<Integer> iterator;
            try (Stream<Integer> stream = allResults ? query.streamAllResultSets(rs -> 1) : query.stream(rs -> 1)) {
                iterator = Stream.iteratorWithoutCloseWarning(stream);
            }

            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            verify(statement, never()).executeQuery();
            verify(statement, never()).execute();
            verify(statement, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closingDuringMappingReleasesTheCursorAfterTheCurrentValueIsRead(final boolean allResults) throws SQLException {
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
                stream.close();
                // Closing a driver cursor from inside one of its own getters is unsafe.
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
    void closingDuringExecutionReleasesTheResultThatHasNotYetReachedTheIterator(final boolean allResults) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> stream = allResults ? query.streamAllResultSets(rs -> 1) : query.stream(rs -> 1)) {
            // Simulate a synchronous driver or logging callback without changing the process-wide SQL log handler.
            if (allResults) {
                when(statement.execute()).thenAnswer(invocation -> {
                    stream.close();
                    return true;
                });
            } else {
                when(statement.executeQuery()).thenAnswer(invocation -> {
                    stream.close();
                    return rows;
                });
            }
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertFalse(iterator.hasNext());
            verify(rows).close();
            verify(rows, never()).next();
            if (allResults) {
                verify(statement).getMoreResults();
            }
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            verify(statement, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { -1, 0, 2 })
    void closingDuringExecutionHonorsTheFirstUpdateCount(final int count) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.getUpdateCount()).thenReturn(count, -1);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = query.streamAllResultSets(row -> 1)) {
            when(statement.execute()).thenAnswer(invocation -> {
                results.close();
                return false;
            });
            assertFalse(Stream.iteratorWithoutCloseWarning(results).hasNext());
            verify(statement, times(count < 0 ? 0 : 1)).getMoreResults();
            verify(statement, never()).getResultSet();
            verify(statement, never()).close();
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void closingDuringCursorLookupDoesNotRepeatTheLookupOrExtractFromTheClosedCursor(final boolean viaQuery, final boolean directNext) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getUpdateCount()).thenReturn(-1);
        final Jdbc.ResultExtractor<Integer> extractor = row -> row.getInt(1);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = viaQuery ? query.streamAllResultSets(extractor) : JdbcUtil.streamAllResultSets(statement, extractor)) {
            when(statement.getResultSet()).thenAnswer(invocation -> {
                results.close();
                return rows;
            }).thenThrow(new SQLException("looked up a cursor twice"));
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(results);
            if (!directNext) {
                assertFalse(iterator.hasNext());
            }
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(statement).getResultSet();
            verify(rows).close();
            verify(rows, never()).getInt(1);
            verify(statement, never()).close();
            if (viaQuery) {
                verify(statement).getMoreResults();
            } else {
                verify(statement, never()).getMoreResults();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void closingDuringResultMetadataLookupCannotAdvanceOrExtractEarly(final boolean viaQuery, final boolean directNext) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        final Jdbc.BiResultExtractor<Integer> extractor = (row, labels) -> row.getInt(1);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = viaQuery ? query.streamAllResultSets(extractor) : JdbcUtil.streamAllResultSets(statement, extractor)) {
            when(rows.getMetaData()).thenAnswer(invocation -> {
                results.close();
                verify(statement, never()).getMoreResults();
                verify(rows, never()).close();
                return null;
            });
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(results);
            if (!directNext) {
                assertTrue(iterator.hasNext());
            }
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, never()).getInt(1);
            verify(rows).close();
            verify(statement, times(viaQuery ? 1 : 0)).getMoreResults();
            verify(statement, never()).close();
        }
    }

    @ParameterizedTest
    @CsvSource({ "execute,true", "execute,false", "claim,true", "claim,false", "row,true", "row,false", "filter,true", "filter,false", "metadata,true",
            "metadata,false", "direct,true", "direct,false" })
    void closingSingleResultStreamWaitsForTheDriverBeforeDraining(final String stage, final boolean autoClose) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData database = mock(DatabaseMetaData.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(database);
        when(database.getDriverName()).thenReturn("MySQL Connector/J");
        final ResultSet rows = mock(ResultSet.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        final AtomicBoolean inCallback = new AtomicBoolean();
        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(autoClose);
             Stream<Integer> results = stage.equals("metadata") ? query.stream((row, labels) -> row.getInt(1))
                     : query.stream(row -> row.getBoolean(1), row -> row.getInt(1))) {
            final Runnable cancel = () -> {
                inCallback.set(true);
                results.close();
                inCallback.set(false);
            };
            when(statement.getMoreResults()).thenAnswer(invocation -> {
                assertFalse(inCallback.get());
                return false;
            });
            when(rows.next()).thenAnswer(invocation -> {
                if (stage.equals("row") || stage.equals("direct")) {
                    cancel.run();
                }
                return true;
            }).thenAnswer(invocation -> {
                assertFalse(inCallback.get(), "Do not call next() recursively while draining a streaming cursor");
                return false;
            });
            switch (stage) {
                case "execute" -> when(statement.execute()).thenAnswer(invocation -> {
                    cancel.run();
                    return true;
                });
                case "claim" -> when(statement.getResultSet()).thenAnswer(invocation -> {
                    cancel.run();
                    return rows;
                });
                case "filter" -> when(rows.getBoolean(1)).thenAnswer(invocation -> {
                    cancel.run();
                    return false;
                });
                case "metadata" -> when(rows.getMetaData()).thenAnswer(invocation -> {
                    cancel.run();
                    return null;
                });
                default -> {
                }
            }
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(results);
            if (!stage.equals("direct")) {
                assertEquals(stage.equals("metadata"), iterator.hasNext());
            }
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, times(stage.equals("filter") ? 1 : 0)).getBoolean(1);
            verify(rows, never()).getInt(1);
            verify(rows, times(2)).next();
            verify(rows).close();
            verify(statement).getMoreResults();
            verify(statement, times(autoClose ? 1 : 0)).close();
        }
    }

    @Test
    void checkingForRowsDuringExecutionCannotExecuteTheStatementTwice() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenReturn(42);
        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Integer> stream = query.stream(rs -> rs.getInt(1))) {
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            when(statement.executeQuery()).thenAnswer(invocation -> {
                assertFalse(iterator.hasNext());
                verify(rows, never()).next();
                return rows;
            }).thenThrow(new SQLException("recursive execution"));

            assertEquals(42, iterator.next());
            assertFalse(iterator.hasNext());
            assertFalse(iterator.hasNext());
            verify(rows).close();
        }
        verify(statement).executeQuery();
        verify(rows, times(2)).next();
        verify(rows).close();
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reentrantCursorCloseAtEndOfRowsPreservesTheStatementFailure(final boolean directNext) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("statement failed after the last row");
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenReturn(42);
        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Integer> stream = query.stream(rs -> rs.getInt(1))) {
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
            final ResultSetProxy cursor = ResultSetProxy.wrap(rows, false, () -> {
                assertFalse(iterator.hasNext());
                rows.close();
                throw failure;
            });
            when(statement.executeQuery()).thenReturn(cursor);

            assertEquals(42, iterator.next());
            final UncheckedSQLException thrown = directNext ? assertThrows(UncheckedSQLException.class, iterator::next)
                    : assertThrows(UncheckedSQLException.class, iterator::hasNext);
            assertSame(failure, thrown.getCause());
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            verify(statement).close();
        }
        verify(statement).executeQuery();
        verify(rows, times(2)).next();
        verify(rows).close();
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    void exhaustionClosesEachCursorOnceAndLeavesTheReusableQueryOpen(final int overload) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.executeQuery()).thenReturn(first, second);
        when(first.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(first.next()).thenReturn(true, false);
        when(first.getInt(1)).thenReturn(42);
        when(second.next()).thenReturn(true, false);
        when(second.getInt(1)).thenReturn(7);

        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false)) {
            try (Stream<Integer> stream = switch (overload) {
                case 0 -> query.stream(rs -> rs.getInt(1));
                case 1 -> query.stream((rs, labels) -> rs.getInt(labels.size()));
                case 2 -> query.stream(rs -> true, rs -> rs.getInt(1));
                default -> query.stream((rs, labels) -> labels.size() == 1, (rs, labels) -> rs.getInt(1));
            }) {
                final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
                verify(statement, never()).executeQuery();
                assertEquals(42, iterator.next());
                assertFalse(iterator.hasNext());
                verify(first).close();
                verify(statement, never()).close();
            }

            verify(first).close();
            try (Stream<Integer> stream = query.stream(rs -> rs.getInt(1))) {
                assertEquals(7, stream.first().get());
            }
            verify(second).close();
            verify(statement, never()).close();
        }
        verify(statement).close();
    }

    @Test
    void closingTheStreamInvalidatesAPrefetchedRow() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        try (PreparedQuery query = new PreparedQuery(statement).closeAfterExecution(false)) {
            final Iterator<Integer> iterator;
            try (Stream<Integer> stream = query.stream(rs -> rs.getInt(1))) {
                iterator = Stream.iteratorWithoutCloseWarning(stream);
                assertTrue(iterator.hasNext());
            }

            verify(rows).close();
            // Calling next() directly after a successful hasNext() used to map the already closed cursor.
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, never()).getInt(1);
        }
    }
}
