package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

@Tag("base-test")
class CallableQueryResultDrainTest {

    private static CallableStatement streamingStatement() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        return stmt;
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "query", "list", "out", "listOut", "listWithLabelsOut" })
    void repeatedDriverFailureWhileDrainingKeepsTheOriginalException(final String operation) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("stream disconnected");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rows);
        when(stmt.getUpdateCount()).thenReturn(-1);
        // The same exception can escape both next() and a second read of the cursor during close.
        when(rows.next()).thenThrow(failure);

        try (CallableQuery query = new CallableQuery(stmt)) {
            assertSame(failure, assertThrows(SQLException.class, () -> {
                switch (operation) {
                    case "scalar" -> query.queryForInt();
                    case "query" -> query.query(ResultSet::next);
                    case "list" -> query.list(row -> row.getInt(1));
                    case "out" -> query.queryAndGetOutParameters(ResultSet::next);
                    case "listOut" -> query.listAndGetOutParameters(row -> row.getInt(1));
                    case "listWithLabelsOut" -> query.listAndGetOutParameters((row, labels) -> row.getInt(1));
                    default -> throw new AssertionError(operation);
                }
            }));
            assertEquals(0, failure.getSuppressed().length);
            verify(stmt).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "out", "prefetched", "delivered", "execute", "updateFirst" })
    void streamingCleanupUsesEachCursorOnceAndSkipsUpdateCounts(final String operation) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet first = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        when(first.next()).thenReturn(true, false).thenThrow(new SQLException("Already at end"));
        when(last.next()).thenReturn(true, false).thenThrow(new SQLException("Already at end"));
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(first, last).thenThrow(new SQLException("No current cursor"));
        when(stmt.getMoreResults()).thenReturn(false, true, false).thenThrow(new SQLException("No more results"));
        when(stmt.getUpdateCount()).thenReturn(1, -1);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            if ("execute".equals(operation) || "updateFirst".equals(operation)) {
                if ("updateFirst".equals(operation)) {
                    when(stmt.execute()).thenReturn(false);
                    when(stmt.getUpdateCount()).thenReturn(0, 1, -1);
                    when(stmt.getMoreResults()).thenReturn(true, false, true, false).thenThrow(new SQLException("No more results"));
                }
                query.executeAndGetOutParameters();
            } else if ("single".equals(operation) || "out".equals(operation)) {
                final Jdbc.ResultExtractor<Boolean> read = rs -> rs.next() && !rs.next();
                assertEquals(Boolean.TRUE, "single".equals(operation) ? query.query(read) : query.queryAndGetOutParameters(read)._1);
            } else {
                final var iterator = JdbcUtil.iterateAllResultSets(stmt, stmt.execute());
                if ("prefetched".equals(operation)) {
                    assertTrue(iterator.hasNext());
                } else {
                    assertTrue(iterator.next().next());
                }
                iterator.closeResource();
            }

            verify(first, times(2)).next();
            verify(last, times(2)).next();
            verify(first, never()).close();
            verify(last).close();
            verify(stmt, times(2)).getResultSet();
            verify(stmt, times("updateFirst".equals(operation) ? 4 : 3)).getMoreResults();
        }
    }

    @Test
    void outOnlyCallDoesNotAdvancePastTheInitialEndMarker() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getInt(1)).thenReturn(42);
        when(stmt.getMoreResults()).thenThrow(new SQLException("Already at end"));

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false).registerOutParameter(1, Types.INTEGER)) {
            assertEquals(Integer.valueOf(42), query.executeAndGetOutParameters().getOutParamValue(1));
            verify(stmt, never()).getMoreResults();
            verify(stmt, never()).getResultSet();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "query", "queryWithLabels", "list", "two", "three" })
    void reusableCallAdvancesOnlyToTheEndBeforeReadingOutParameters(final String operation) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final AtomicInteger position = new AtomicInteger();
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenAnswer(invocation -> {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(metadata);
            when(rs.next()).thenReturn(true, false);
            return rs;
        });

        // Three result sets followed by an update count and then the end marker. Advancing again is an error.
        final Answer<Boolean> advance = invocation -> switch (position.incrementAndGet()) {
            case 1, 2 -> true;
            case 3, 4 -> false;
            default -> throw new SQLException("Advanced past the end of the call");
        };
        when(stmt.getMoreResults()).thenAnswer(advance);
        when(stmt.getMoreResults(anyInt())).thenAnswer(advance);
        when(stmt.getUpdateCount()).thenReturn(5, -1);
        when(stmt.getInt(1)).thenAnswer(invocation -> {
            assertEquals(4, position.get());
            return 42;
        });

        final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> "row";
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false).registerOutParameter(1, Types.INTEGER)) {
            final Jdbc.OutParamResult output = switch (operation) {
                case "query" -> query.queryAndGetOutParameters(rs -> "row")._2;
                case "queryWithLabels" -> query.queryAndGetOutParameters(extractor)._2;
                case "list" -> query.listAndGetOutParameters(rs -> "row")._2;
                case "two" -> query.query2ResultSetsAndGetOutParameters(extractor, extractor)._3;
                case "three" -> query.query3ResultSetsAndGetOutParameters(extractor, extractor, extractor)._4;
                default -> throw new AssertionError(operation);
            };
            assertEquals(Integer.valueOf(42), output.<Integer> getOutParamValue(1));
            assertFalse(query.isClosed);
            assertEquals(4, position.get());
        }
    }

    @Test
    void failedOutReadDoesNotTriggerAnotherDrain() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("OUT read failed");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(mock(ResultSet.class));
        when(stmt.getMoreResults()).thenReturn(false).thenThrow(new SQLException("Unexpected extra drain"));
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getInt(1)).thenThrow(failure);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false).registerOutParameter(1, Types.INTEGER)) {
            assertSame(failure, assertThrows(SQLException.class, () -> query.queryAndGetOutParameters(rs -> "row")));
            assertEquals(0, failure.getSuppressed().length);
            verify(stmt).getMoreResults();
        }
    }

    @Test
    void streamingCloseDrainsRowsWhenTheDriverLacksIsClosed() throws SQLException {
        for (final Throwable unsupported : List.of(new SQLFeatureNotSupportedException(), new AbstractMethodError(), new UnsupportedOperationException())) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.isClosed()).thenThrow(unsupported);
            when(rs.next()).thenReturn(true, false);
            final ResultSetProxy proxy = ResultSetProxy.wrap(rs, true);

            proxy.close();
            proxy.close();

            verify(rs, times(2)).next();
            verify(rs, never()).close();
        }
    }
}
