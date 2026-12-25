package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

class AbstractQueryStreamTest extends AbstractQueryTestSupport {

    public record Payload(Blob payload) {
    }

    @ParameterizedTest
    @ValueSource(strings = { "bean", "builder", "disposable", "typed", "adapted" })
    void countedRowsDoNotAcquireHandlesForBeansOrDisposableViews(final String kind) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("payload");
        when(rs.next()).thenReturn(true, true, false);

        final Stream<?> rows = switch (kind) {
            case "bean" -> query.stream(Payload.class);
            case "builder" -> query.stream(Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).to(Payload.class));
            case "disposable" -> query.stream(Jdbc.RowMapper.toDisposableObjArray());
            case "typed" -> query.stream(Jdbc.BiRowMapper.toDisposableObjArray(Payload.class));
            default -> query.stream(Jdbc.BiRowMapper.to(Payload.class).toRowMapper().toBiRowMapper());
        };
        assertEquals(2, rows.count());
        verify(rs, never()).getBlob(1);
        verify(rs, never()).getObject(1);
        verify(rs).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "dataset", "list", "custom" })
    void countingWholeResultsReleasesOnlyUndeliveredOwnedHandles(final String kind) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        final SQLXML xml = Mockito.mock(SQLXML.class);
        final Blob blob = Mockito.mock(Blob.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("payload");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(xml);
        when(rs.getBlob(1)).thenReturn(blob);

        final Stream<?> results = switch (kind) {
            case "dataset" -> query.streamAllResultSets();
            case "list" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB));
            default -> query.streamAllResultSets((Jdbc.ResultExtractor<Blob>) result -> result.getBlob(1));
        };
        assertEquals(1, results.count());
        verify(xml, Mockito.times(kind.equals("dataset") ? 1 : 0)).free();
        verify(blob, Mockito.times(kind.equals("list") ? 1 : 0)).free();
        if (kind.equals("custom")) {
            verify(rs).getBlob(1);
        }
        verify(rs).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "builder", "disposable", "adapted" })
    void countingListsOfBeansOrDisposableRowsDrainsWithoutMapping(final String kind) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("payload");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getBoolean(2)).thenReturn(true, false);
        final Jdbc.RowFilter filter = row -> row.getBoolean(2);
        final var bean = Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).to(Payload.class);

        final Stream<?> results = switch (kind) {
            case "class" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Payload.class));
            case "builder" -> query.streamAllResultSets(Jdbc.BiResultExtractor.toList(filter.toBiRowFilter(), bean));
            case "disposable" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(filter, Jdbc.RowMapper.toDisposableObjArray()));
            default -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(filter, bean.toRowMapper()).toBiResultExtractor());
        };
        assertEquals(1, results.count());
        verify(rs, Mockito.times(3)).next();
        verify(rs, Mockito.times(kind.equals("class") ? 0 : 2)).getBoolean(2);
        verify(rs, never()).getObject(1);
        verify(rs, never()).getBlob(1);
        verify(rs).close();
    }

    @Test
    void advancingWholeResultsProtectsEchoedInputsAndLeavesTheNextResultForDelivery() throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet next = Mockito.mock(ResultSet.class);
        final Blob input = Mockito.mock(Blob.class);
        final Blob owned = Mockito.mock(Blob.class);
        final Blob delivered = Mockito.mock(Blob.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, next);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.next()).thenReturn(true, true, false);
        when(first.getBlob(1)).thenReturn(input, owned);
        when(next.next()).thenReturn(true, false);
        when(next.getBlob(1)).thenReturn(delivered);

        query.setBlob(1, input);
        try (Stream<List<Blob>> results = query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB))) {
            final ObjIteratorEx<List<Blob>> iterator = (ObjIteratorEx<List<Blob>>) Stream.iteratorWithoutCloseWarning(results);
            iterator.advance(1);
            assertSame(delivered, iterator.next().getFirst());
        }
        verify(input, never()).free();
        verify(owned).free();
        verify(delivered, never()).free();
        verify(first).close();
        verify(next).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "advance", "readFailure", "closeFailure" })
    void laterResultsDoNotFreeHandlesDeliveredOrReleasedByEarlierResults(final String operation) throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        final ResultSet third = Mockito.mock(ResultSet.class);
        final Blob shared = Mockito.mock(Blob.class);
        final Blob other = Mockito.mock(Blob.class);
        when(preparedStatement.execute()).thenReturn(true);
        final SQLException failure = new SQLException("second cursor " + operation);
        final ResultSet secondCursor = "closeFailure".equals(operation) ? ResultSetProxy.wrap(second, false, () -> {
            throw failure;
        }) : second;
        when(preparedStatement.getResultSet()).thenReturn(first, secondCursor, third);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.next()).thenReturn(true, false);
        when(first.getBlob(1)).thenReturn(shared);
        if ("readFailure".equals(operation)) {
            when(second.next()).thenReturn(true, true).thenThrow(failure);
        } else {
            when(second.next()).thenReturn(true, true, false);
        }
        when(second.getBlob(1)).thenReturn(shared, other);
        when(third.next()).thenReturn(true, false);
        when(third.getBlob(1)).thenReturn(other);

        try (Stream<List<Blob>> results = query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB))) {
            final ObjIteratorEx<List<Blob>> iterator = (ObjIteratorEx<List<Blob>>) Stream.iteratorWithoutCloseWarning(results);
            assertSame(shared, iterator.next().getFirst());
            if (operation.endsWith("Failure")) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::next).getCause());
            } else if ("advance".equals(operation)) {
                iterator.advance(1);
                iterator.advance(1);
            } else {
                assertEquals(2, iterator.count());
            }
        }
        verify(shared, never()).free();
        verify(other).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "dataset", "filtered", "scalar", "array", "list", "map", "typedArray", "typedList", "typedMap", "adapter", "customList" })
    void trackingChecksLaterValuesInAMixedColumnAndProtectsOnlyDeliveredHandles(final String kind) throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.getMetaData()).thenReturn(metadata);
        when(second.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("payload");

        // A stable scalar class early in the result does not describe the whole column.
        // Even the same wrapper class can hold a scalar on one row and a handle on the next.
        final SQLXML shared = Mockito.mock(SQLXML.class);
        final SQLXML wrapped = Mockito.mock(SQLXML.class);
        final SQLXML discarded = Mockito.mock(SQLXML.class);
        when(first.next()).thenReturn(true, true, true, true, true, true, false);
        when(first.getObject(1)).thenReturn(1.5, 2.5, null, shared, Optional.of("text"), Optional.of(wrapped));
        when(second.next()).thenReturn(true, true, true, false);
        when(second.getObject(1)).thenReturn(shared, wrapped, discarded);

        final Stream<?> results = switch (kind) {
            case "dataset" -> query.streamAllResultSets();
            case "filtered" -> query.streamAllResultSets(Jdbc.ResultExtractor.toDataset((Jdbc.RowFilter) rs -> true));
            case "scalar" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_OBJECT));
            case "array" -> query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY));
            case "list" -> query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_LIST));
            case "map" -> query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_MAP));
            case "typedArray" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Object[].class));
            case "typedList" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(List.class));
            case "typedMap" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Map.class));
            case "adapter" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT)));
            default -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(PrefixedRow.class));
        };
        try (results) {
            final ObjIteratorEx<?> iterator = (ObjIteratorEx<?>) Stream.iteratorWithoutCloseWarning(results);
            assertNotNull(iterator.next());
            assertEquals(1, iterator.count());
        }
        verify(first, Mockito.times(6)).getObject(1);
        verify(shared, never()).free();
        verify(wrapped, never()).free();
        verify(discarded).free();
        // A later operation on the same thread must not inherit the completed stream's protection.
        JdbcUtil.releaseUndeliveredHandle(shared, null);
        verify(shared).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "delivered", "overwritten", "counted" })
    void onlyDeliveredHoldersProtectTheirValueAfterTheCursorCloses(final String mode) throws SQLException {
        final boolean overwritten = !"delivered".equals(mode);
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        final SQLXML old = Mockito.mock(SQLXML.class);
        final SQLXML delivered = Mockito.mock(SQLXML.class);
        final Holder<SQLXML> cell = Holder.of(old);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.next()).thenReturn(true, false);
        when(first.getObject(1)).thenReturn(Optional.of(cell));
        Mockito.doAnswer(invocation -> {
            cell.setValue(delivered);
            return null;
        }).when(first).close();
        when(second.next()).thenReturn(true, true, false);
        when(second.getObject(1)).thenReturn(old, delivered);

        if (overwritten) {
            final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
            when(first.getMetaData()).thenReturn(metadata);
            when(second.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(2, 1);
            when(metadata.getColumnLabel(1)).thenReturn("payload");
            when(metadata.getColumnLabel(2)).thenReturn("payload");
            when(first.getObject(2)).thenReturn("replacement");
        }
        try (Stream<?> results = overwritten ? query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_MAP))
                : query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_OBJECT))) {
            final ObjIteratorEx<?> iterator = (ObjIteratorEx<?>) Stream.iteratorWithoutCloseWarning(results);
            if ("counted".equals(mode)) {
                assertEquals(2, iterator.count());
            } else {
                assertEquals(overwritten ? List.of(Map.of("payload", "replacement")) : List.of(Optional.of(cell)), iterator.next());
                assertEquals(1, iterator.count());
            }
            assertSame(delivered, cell.getValue());
        }
        verify(old).free();
        verify(delivered, Mockito.times(overwritten ? 1 : 0)).free();
    }

    public static final class PrefixedRow extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        public PrefixedRow() {
            add("prefix");
        }
    }

    @Test
    void failedCleanupOfACountedResultStillClosesTheStatement() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final Blob blob = Mockito.mock(Blob.class);
        final SQLException failure = new SQLException("free");
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(rs.next()).thenReturn(true, false);
        when(rs.getBlob(1)).thenReturn(blob);
        Mockito.doThrow(failure).when(blob).free();

        final Stream<?> results = query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB));
        assertSame(failure, assertThrows(UncheckedSQLException.class, results::count).getCause());
        verify(blob).free();
        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    void countingMatchesDoesNotFetchUndeliveredBlobs() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getBoolean(2)).thenReturn(true, false, true);

        assertEquals(2, query.stream(row -> row.getBoolean(2), Jdbc.Columns.ColumnOne.GET_BLOB).count());
        verify(rs, never()).getBlob(1);
        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    void advancingTheRowIteratorOnlyFetchesDeliveredBlobs() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final Blob blob = Mockito.mock(Blob.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getBlob(1)).thenReturn(blob);

        try (Stream<Blob> stream = query.stream(Jdbc.Columns.ColumnOne.GET_BLOB)) {
            final ObjIteratorEx<Blob> rows = (ObjIteratorEx<Blob>) Stream.iteratorWithoutCloseWarning(stream);
            assertTrue(rows.hasNext());
            rows.advance(2);
            assertSame(blob, rows.next());
            assertFalse(rows.hasNext());
        }
        verify(rs).getBlob(1);
        verify(blob, never()).free();
        verify(rs).close();
        verify(preparedStatement).close();
    }

    // A custom getter belongs to a column of the builder's row, not to a custom mapper: a counted row must not fetch
    // the handles of the built-in getters next to it, which nobody would free.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void countingBuilderRowsBypassesCustomGettersAndOwnedHandles(final boolean withLabels) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("name");
        when(metadata.getColumnLabel(2)).thenReturn("payload");
        when(rs.next()).thenReturn(true, true, false);

        final Stream<Object[]> rows = withLabels
                ? query.stream(
                        Jdbc.BiRowMapper.builder().get("name", (row, i) -> row.getString(i)).get("payload", Jdbc.ColumnGetter.GET_BLOB).to(Object[].class))
                : query.stream(Jdbc.RowMapper.builder().get(1, (row, i) -> row.getString(i)).get(2, Jdbc.ColumnGetter.GET_BLOB).toArray());

        assertEquals(2, rows.count());
        verify(rs, never()).getString(1);
        verify(rs, never()).getBlob(2);
        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    void countingStillInvokesACustomRowMapper() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);

        assertEquals(2, query.stream(row -> row.getString(1)).count());
        verify(rs, Mockito.times(2)).getString(1);
    }

    @Test
    void stream_closesStatementOwnedResultUsingItsHandler() throws SQLException {
        final ResultSet delegate = Mockito.mock(ResultSet.class);
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, delegate::close);
        when(preparedStatement.executeQuery()).thenReturn(proxy);
        when(delegate.next()).thenReturn(true, false);
        when(delegate.getString(1)).thenReturn("first");

        assertEquals(List.of("first"), query.stream(rs -> rs.getString(1)).toList());
        assertTrue(proxy.isClosed());
        verify(delegate).close();
        verify(preparedStatement).close();
    }

    @Test
    void stream_propagatesStatementErrorReportedByResultCloseHandler() throws SQLException {
        final ResultSet delegate = Mockito.mock(ResultSet.class);
        final SQLException failure = new SQLException("failure after last row");
        final ResultSetProxy proxy = ResultSetProxy.wrap(delegate, false, () -> {
            throw failure;
        });
        when(preparedStatement.executeQuery()).thenReturn(proxy);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> query.stream(rs -> rs.getString(1)).toList());
        assertSame(failure, thrown.getCause());
        assertTrue(proxy.isClosed());
        verify(delegate, never()).close();
        verify(preparedStatement).close();
    }

    @Test
    public void testStream_WithRowFilter_CreatesPipeline() throws SQLException {
        try (Stream<String> stream = query.stream(r -> true, r -> r.getString(1))) {
            assertNotNull(stream);
        }

        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
    }

    @Test
    public void testStream_WithBiRowFilter_CreatesPipeline() throws SQLException {
        try (Stream<String> stream = query.stream((r, labels) -> true, (r, labels) -> "val")) {
            assertNotNull(stream);
        }

        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
    }

    @Test
    public void testStream_WithRowFilter_Consumed() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        try (Stream<String> s = query.stream((r) -> true, r -> r.getString(1))) {
            final List<String> result = s.toList();
            assertEquals(0, result.size());
        }
    }

    @Test
    public void testStream_WithBiRowFilter_Consumed() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        try (Stream<String> s = query.stream((r, labels) -> true, (r, labels) -> "val")) {
            final List<String> result = s.toList();
            assertEquals(0, result.size());
        }
        verify(rs, never()).getMetaData();
        verify(rs).close();
    }

    @Tag("2025")
    @DisplayName("stream(null) should throw IllegalArgumentException mentioning targetType")
    @Test
    public void testStream_NullTargetType_ThrowsIllegalArgumentException() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.stream((Class<?>) null));
        assertTrue(iae.getMessage().contains("targetType"));
    }

    // Regression: stream(Class) built its bean mapper eagerly, outside any cleanup, so a bean class with invalid property
    // metadata threw from stream(Class) and left the query (and a DataSource query's connection) open with no stream to close.
    @Test
    public void testStream_InvalidBeanTargetType_ClosesQuery() throws SQLException {
        for (final boolean closeAfterExecution : new boolean[] { true, false }) {
            final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
            final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(closeAfterExecution);

            final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> streamQuery.stream(BlankPaddedColumnBean.class));

            assertTrue(iae.getMessage().contains("whitespace"));
            assertTrue(streamQuery.isClosed);
            verify(statement).close();
            verify(statement, never()).executeQuery();
        }
    }

    public static class BlankPaddedColumnBean {
        @Column(" name ")
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Test
    public void testStream_RowMapper_ExecuteQueryThrows_WrapsUncheckedSQLException() throws SQLException {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("forced"));
        Stream<String> stream = query.stream(rs -> rs.getString(1));
        assertThrows(UncheckedSQLException.class, stream::toList);
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_NoArg() throws SQLException {
        try (Stream<?> stream = query.streamAllResultSets()) {
            assertNotNull(stream);
        }
        verify(preparedStatement, never()).execute();
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_WithResultExtractor() throws SQLException {
        try (Stream<String> stream = query.streamAllResultSets(Jdbc.ResultExtractor.TO_DATASET.andThen(ds -> "result"))) {
            assertNotNull(stream);
        }
        verify(preparedStatement, never()).execute();
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_WithBiResultExtractor() throws SQLException {
        try (Stream<String> stream = query.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET.andThen(ds -> "result"))) {
            assertNotNull(stream);
        }
        verify(preparedStatement, never()).execute();
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_ConsumeStream_HitsExecuteSupplier() throws SQLException {
        when(preparedStatement.execute()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);

        try (com.landawn.abacus.util.stream.Stream<com.landawn.abacus.util.Dataset> s = query.streamAllResultSets()) {
            assertNotNull(s);
            final java.util.List<com.landawn.abacus.util.Dataset> results = s.toList();
            assertEquals(0, results.size());
        }
        verify(preparedStatement).execute();
    }

    @Test
    public void testStreamAllResultSetsClosingBeforeTraversalLeavesReusableStatementUntouched() throws SQLException {
        query.closeAfterExecution(false);
        when(preparedStatement.getMoreResults()).thenThrow(new SQLException("Statement has not been executed"));

        try (Stream<String> results = query.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "value")) {
            assertNotNull(results);
        }
        try (Stream<String> results = query.streamAllResultSets((Jdbc.BiResultExtractor<String>) (rs, labels) -> "value")) {
            assertNotNull(results);
        }

        verify(preparedStatement, never()).execute();
        verify(preparedStatement, never()).getMoreResults();
        verify(preparedStatement, never()).getUpdateCount();
        verify(preparedStatement, never()).close();
        assertFalse(query.isClosed);
    }

    @Test
    public void testStreamAllResultSets_WithBiResultExtractor_MultipleResultSets() throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);

        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        // -1 update count signals "no more results" so the fully-drained iterator terminates.
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.getMetaData()).thenReturn(meta);
        when(second.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);

        try (Stream<String> stream = query.streamAllResultSets((Jdbc.BiResultExtractor<String>) (rs, labels) -> "value")) {
            final List<String> result = stream.toList();
            assertEquals(List.of("value", "value"), result);
        }

        verify(first).close();
        verify(second).close();
    }

    @Test
    public void testStreamAllResultSetsRejectsLiveResultSetDuringConsumption() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(rs.getMetaData()).thenReturn(Mockito.mock(ResultSetMetaData.class));

        try (Stream<ResultSet> results = query.streamAllResultSets((resultSet, labels) -> resultSet)) {
            verify(preparedStatement, never()).execute();
            assertThrows(UnsupportedOperationException.class, results::toList);
        }

        verify(rs, Mockito.atLeastOnce()).close();
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_ResultExtractor_ExecuteThrows_WrapsUncheckedSQLException() throws SQLException {
        when(preparedStatement.execute()).thenThrow(new SQLException("forced"));
        Stream<List<String>> stream = query.streamAllResultSets((Jdbc.ResultExtractor<List<String>>) rs -> new ArrayList<>());
        assertThrows(UncheckedSQLException.class, stream::toList);
        verify(preparedStatement).close();
    }

    @Test
    public void testStreamAllResultSets_CloseClosesBufferedResultSetAndDrainsReusableStatement() throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);

        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(preparedStatement.getMoreResults()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        try (Stream<String> stream = query.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "value")) {
            final java.util.Iterator<String> iter = stream.iterator();
            assertTrue(iter.hasNext());
            assertEquals("value", iter.next());
            assertTrue(iter.hasNext());
        }

        verify(first).close();
        verify(second).close();
        verify(preparedStatement).getMoreResults();
        verify(preparedStatement, never()).close();
    }

    // Regression: with closeAfterExecution(false), closing a partially consumed streamAllResultSets stream after
    // the caller had already closed the query still drained the (closed) statement, so Stream.close() threw the
    // driver's "statement is closed" SQLException wrapped in UncheckedSQLException.
    @Test
    public void testStreamAllResultSetsClosedAfterQueryCloseDoesNotDrainClosedStatement() throws SQLException {
        for (final boolean withColumnLabels : new boolean[] { false, true }) {
            final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
            final ResultSet rs = Mockito.mock(ResultSet.class);
            final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(false);
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(rs);
            when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
            when(statement.getMoreResults()).thenThrow(new SQLException("Statement is closed"));
            when(rs.getMetaData()).thenReturn(Mockito.mock(ResultSetMetaData.class));

            final Stream<String> results = withColumnLabels ? streamQuery.streamAllResultSets((Jdbc.BiResultExtractor<String>) (result, labels) -> "value")
                    : streamQuery.streamAllResultSets((Jdbc.ResultExtractor<String>) result -> "value");
            final java.util.Iterator<String> iter = results.iterator();
            assertEquals("value", iter.next());

            streamQuery.close();
            assertDoesNotThrow(results::close);

            verify(statement, never()).getMoreResults();
            verify(statement).close();
        }
    }

    @Test
    public void testStreamAllResultSetsClosingBeforeTraversalStillClosesOwnedStatement() throws SQLException {
        for (final boolean withColumnLabels : new boolean[] { false, true }) {
            final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
            final TestQuery ownedQuery = new TestQuery(statement);

            try (Stream<String> results = withColumnLabels ? ownedQuery.streamAllResultSets((Jdbc.BiResultExtractor<String>) (rs, labels) -> "value")
                    : ownedQuery.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "value")) {
                assertNotNull(results);
            }

            verify(statement, never()).execute();
            verify(statement, never()).getMoreResults();
            verify(statement).close();
            assertTrue(ownedQuery.isClosed);
        }
    }

    @Test
    public void testStreamAllResultSetsFailedExecutionDoesNotDrainReusableStatementOnClose() throws SQLException {
        final SQLException executionFailure = new SQLException("execution failed");
        when(preparedStatement.execute()).thenThrow(executionFailure);
        when(preparedStatement.getMoreResults()).thenThrow(new SQLException("Statement has not been executed"));
        query.closeAfterExecution(false);

        try (Stream<String> results = query.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "value")) {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, results::toList);
            assertSame(executionFailure, thrown.getCause());
        }
        try (Stream<String> results = query.streamAllResultSets((Jdbc.BiResultExtractor<String>) (rs, labels) -> "value")) {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, results::toList);
            assertSame(executionFailure, thrown.getCause());
        }

        verify(preparedStatement, never()).getMoreResults();
        verify(preparedStatement, never()).close();
    }

    // foreach(Class, Consumer<DisposableObjArray>) delegates to forEach(RowConsumer).
    @Test
    public void testForeach_WithEntityClassAndConsumer() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(false);

        // No rows, so the consumer must never be invoked and the delegation must not throw.
        final boolean[] consumed = { false };
        assertDoesNotThrow(() -> query.foreach(AbstractQueryInvalidClassArgumentCloseTest.DatasetRow.class, arr -> consumed[0] = true));
        verify(preparedStatement).executeQuery();
        assertFalse(consumed[0]);
    }

    @Test
    public void testForEach_WithRowFilter_MatchingRow_CallsConsumer() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);

        List<ResultSet> consumed = new ArrayList<>();
        query.forEach(r -> true, consumed::add);
        assertEquals(1, consumed.size());
    }

    @Test
    public void testForEach_WithRowFilter_FilterRejectsRow() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);

        final boolean[] consumed = { false };
        query.forEach((r) -> false, r -> consumed[0] = true);

        assertFalse(consumed[0]);
    }

    // foreach(Class, Consumer<DisposableObjArray>) — null entityClass must throw IllegalArgumentException (bug fix)
    @Test
    public void testForeach_NullEntityClass_ThrowsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> query.foreach(null, arr -> {
        }));
    }
}
