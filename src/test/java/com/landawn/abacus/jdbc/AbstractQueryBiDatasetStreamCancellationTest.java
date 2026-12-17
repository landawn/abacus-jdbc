package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.Stream;

/**
 * {@code streamAllResultSets(BiResultExtractor.TO_DATASET)} reads the metadata once, but a close of the stream from a
 * metadata callback must still stop the read before any row is read, as it does for the other {@code BiResultExtractor}s.
 */
class AbstractQueryBiDatasetStreamCancellationTest extends TestBase {

    private static PreparedStatement statementOf(final ResultSet rows) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        return statement;
    }

    @ParameterizedTest
    @ValueSource(strings = { "metadata", "count", "label", "name" })
    void closingDuringMetadataStopsBeforeAnyRowIsRead(final String stage) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final PreparedStatement statement = statementOf(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);

        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Dataset> stream = query.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET)) {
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

            final Iterator<Dataset> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(metadata, times(stage.equals("metadata") ? 0 : 1)).getColumnCount();
            verify(metadata, times(stage.equals("metadata") || stage.equals("count") ? 0 : 1)).getColumnLabel(1);
            verify(metadata, times(stage.equals("name") ? 1 : 0)).getColumnName(1);
            verify(metadata, never()).getColumnLabel(2);
            verify(rows, never()).next();
            verify(rows).close();
            verify(statement).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOpenStreamReadsTheMetadataOnce(final boolean viaQuery) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(rows.getObject(1)).thenReturn(7);

        final List<Dataset> datasets;
        if (viaQuery) {
            try (PreparedQuery query = new PreparedQuery(statementOf(rows))) {
                datasets = query.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET).toList();
            }
        } else {
            try (Stream<Dataset> stream = AbstractQuery.extractResults(Stream.of(rows), Jdbc.BiResultExtractor.TO_DATASET)) {
                datasets = stream.toList();
            }
        }

        assertEquals(1, datasets.size());
        assertEquals(List.of("id"), datasets.get(0).columnNames());
        assertEquals(7, (Integer) datasets.get(0).get(0, 0));
        verify(rows, times(1)).getMetaData();
        if (!viaQuery) {
            // A query's ResultSetProxy reads the column count again for its own value conversion.
            verify(metadata, times(1)).getColumnCount();
        }
    }
}
