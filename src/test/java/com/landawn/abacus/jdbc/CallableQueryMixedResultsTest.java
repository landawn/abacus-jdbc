package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringReader;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;

class CallableQueryMixedResultsTest extends TestBase {
    private final CallableStatement statement = mock(CallableStatement.class);

    @Test
    void bindingReorderedArgumentsKeepsANonRepeatedReaderLazy() throws SQLException {
        final StringReader text = new StringReader("sample");
        try (CallableQuery query = new CallableQuery(statement)) {
            query.bindArguments(new Object[] { text, 17 }, new int[] { 1, 0 }, new String[] { "number", "text" });
            verify(statement).setInt("number", 17);
            verify(statement).setCharacterStream("text", text);
        }
    }

    @Test
    void objectTypedReaderStillUsesCharacterStreamBinding() throws SQLException {
        final StringReader text = new StringReader("sample");
        Jdbc.setTypedParameter(statement, "text", Type.of(Object.class), text);
        verify(statement).setCharacterStream("text", text);
    }

    private ResultSet[] procedure(final int count, final Blob owned, final int ownedPosition, final Blob loan) throws SQLException {
        final ResultSet[] results = new ResultSet[count];
        for (int i = 0; i < count; i++) {
            final ResultSet result = results[i] = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(result.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("payload");
            when(result.next()).thenReturn(true, false);
            when(result.getBlob(1)).thenReturn(i + 1 == ownedPosition ? owned : loan);
        }
        final int[] next = { 0 };
        final Answer<Boolean> advance = invocation -> ++next[0] < count;
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenAnswer(invocation -> results[next[0]]);
        when(statement.getMoreResults()).thenAnswer(advance);
        when(statement.getMoreResults(anyInt())).thenAnswer(advance);
        when(statement.getUpdateCount()).thenReturn(-1);
        return results;
    }

    @ParameterizedTest
    @CsvSource({ "2, 2, false", "3, 2, false", "3, 3, false", "3, 3, true" })
    void aLaterOwnedResultIsReleasedIfQueryClosePreventsDelivery(final int resultCount, final int ownedPosition, final boolean includeOutputs)
            throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob loan = mock(Blob.class);
        final ResultSet[] results = procedure(resultCount, owned, ownedPosition, loan);
        final Jdbc.BiResultExtractor<List<Blob>> ownedRows = Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB).toBiResultExtractor();
        final Jdbc.BiResultExtractor<Blob> borrowed = (rows, labels) -> rows.next() ? rows.getBlob(1) : null;
        final IllegalStateException closeFailure = new IllegalStateException("close handler failed");
        final CallableQuery query = new CallableQuery(statement);
        query.onClose(() -> {
            throw closeFailure;
        });

        assertSame(closeFailure, assertThrows(IllegalStateException.class, () -> {
            if (resultCount == 2) {
                query.query2ResultSets(borrowed, ownedRows);
            } else if (includeOutputs) {
                query.query3ResultSetsAndGetOutParameters(borrowed, borrowed, ownedRows);
            } else if (ownedPosition == 2) {
                query.query3ResultSets(borrowed, ownedRows, borrowed);
            } else {
                query.query3ResultSets(borrowed, borrowed, ownedRows);
            }
        }));
        verify(owned).free();
        verify(loan, never()).free();
        for (final ResultSet result : results) {
            verify(result).close();
        }
    }
}
