package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.Tuple;

@Tag("2025")
class CallableQueryResultClaimTest {
    private final CallableStatement statement = mock(CallableStatement.class);
    private final ResultSet rows = mock(ResultSet.class);

    private CallableQuery procedureWithMissingFirstResult() throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(rows.getMetaData()).thenReturn(metadata);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenReturn(42);

        // Some drivers report a result set, return null, then supply the first real result on advancement.
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(null, rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getMoreResults()).thenReturn(true, false);
        return new CallableQuery(statement);
    }

    private static int readId(final ResultSet rs) throws SQLException {
        return rs.next() ? rs.getInt(1) : -1;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void allResultsIncludeTheFirstRealResult(final boolean lazy) throws SQLException {
        final CallableQuery query = procedureWithMissingFirstResult();
        if (lazy) {
            try (var stream = query.streamAllResultSets(CallableQueryResultClaimTest::readId)) {
                verify(statement, never()).execute();
                assertEquals(List.of(42), stream.toList());
            }
        } else {
            assertEquals(List.of(42), query.queryAllResultSets(CallableQueryResultClaimTest::readId));
        }
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void missingResultsDoNotOccupyTuplePositions() throws SQLException {
        final Jdbc.BiResultExtractor<Integer> reader = (rs, labels) -> readId(rs);
        assertEquals(Tuple.of(42, null), procedureWithMissingFirstResult().query2ResultSets(reader, reader));
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void actualEndOfResultsIsNeverAdvanced() throws SQLException {
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);
        assertEquals(List.of(), new CallableQuery(statement).queryAllResultSets(CallableQueryResultClaimTest::readId));
        verify(statement, never()).getMoreResults();
        verify(statement, never()).getMoreResults(anyInt());
        verify(statement).close();
    }
}
