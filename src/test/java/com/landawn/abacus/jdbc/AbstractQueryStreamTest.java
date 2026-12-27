package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

class AbstractQueryStreamTest extends AbstractQueryTestSupport {

    public record Payload(Blob payload) {
    }

    public record PairedPayload(Blob payload, Blob other) {
    }

    public static final class StreamingPayload {
        @Type(name = "Blob", scope = Type.Scope.PERSISTENCE)
        public InputStream data;
    }

    public static final class NestedPayload {
        public StreamingPayload nested;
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void advancingWholeResultsProtectsEchoedInputsAndLeavesTheNextResultForDelivery(final boolean bindAfterStreamCreation) throws SQLException {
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

        if (!bindAfterStreamCreation) {
            query.setBlob(1, input);
        }
        try (Stream<List<Blob>> results = query.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB))) {
            if (bindAfterStreamCreation) {
                query.setBlob(1, input);
            }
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
    @ValueSource(booleans = { false, true })
    void lazyRowStreamPreservesAnInputBoundBeforeTheFirstRead(final boolean prefetch) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Blob input = mock(Blob.class);
        when(preparedStatement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(input);
        when(input.length()).thenReturn(1L);
        when(input.getBytes(1, 1)).thenReturn(new byte[] { 42 });

        try (Stream<Object> stream = query.stream(row -> JdbcUtil.getColumnValue(row, 1))) {
            query.setBlob(1, input);
            final Iterator<Object> iterator = Stream.iteratorWithoutCloseWarning(stream);
            if (prefetch) {
                assertTrue(iterator.hasNext());
            }
            assertArrayEquals(new byte[] { 42 }, (byte[]) iterator.next());
        }

        verify(preparedStatement).setBlob(1, input);
        verify(input, never()).free();
        verify(rows).close();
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
        assertDoesNotThrow(() -> query.foreach(AbstractQueryLifecycleTest.DatasetRow.class, arr -> consumed[0] = true));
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

    // -------------------------------------------------------------------------
    // Stream terminal failure suppression, laziness & pre-traversal close checks
    // -------------------------------------------------------------------------

    @Test
    public void testResultSetStreamExtractorFailureKeepsReusableDrainFailureSuppressed() throws SQLException {
        for (final boolean withColumnLabels : new boolean[] { false, true }) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final SQLException extractionFailure = new SQLException("result extraction failed");
            final SQLException drainFailure = new SQLException("remaining result drain failed");
            final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(false);
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(rs);
            when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
            when(statement.getMoreResults()).thenThrow(drainFailure);
            when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
            final Jdbc.ResultExtractor<String> extractor = result -> {
                throw extractionFailure;
            };
            final Jdbc.BiResultExtractor<String> biExtractor = (result, labels) -> {
                throw extractionFailure;
            };

            try (Stream<String> results = withColumnLabels ? streamQuery.streamAllResultSets(biExtractor) : streamQuery.streamAllResultSets(extractor)) {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, results::toList);
                assertSame(extractionFailure, thrown.getCause());
                assertEquals(1, thrown.getSuppressed().length);
                assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException);
                assertSame(drainFailure, thrown.getSuppressed()[0].getCause());
            }

            verify(rs).close();
            verify(statement).getMoreResults();
            verify(statement, never()).close();
            assertFalse(streamQuery.isClosed);
        }
    }

    @Test
    public void testResultSetStreamReadFailureKeepsCloseHandlerFailureSuppressed() throws SQLException {
        for (final boolean withColumnLabels : new boolean[] { false, true }) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final SQLException readFailure = new SQLException("advancing result sets failed");
            final IllegalStateException closeFailure = new IllegalStateException("query close handler failed");
            final TestQuery streamQuery = new TestQuery(statement).onClose(() -> {
                throw closeFailure;
            });
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(rs);
            when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(readFailure);
            when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));

            try (Stream<String> results = withColumnLabels ? streamQuery.streamAllResultSets((Jdbc.BiResultExtractor<String>) (result, labels) -> "value")
                    : streamQuery.streamAllResultSets((Jdbc.ResultExtractor<String>) result -> "value")) {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, results::toList);
                assertSame(readFailure, thrown.getCause());
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            verify(rs).close();
            verify(statement).close();
            assertTrue(streamQuery.isClosed);
        }
    }

    @Test
    public void testResultSetStreamsRejectQueryClosedBeforeTraversal() throws SQLException {
        for (final boolean closeAfterExecution : new boolean[] { false, true }) {
            for (final boolean withColumnLabels : new boolean[] { false, true }) {
                final PreparedStatement statement = mock(PreparedStatement.class);
                final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(closeAfterExecution);
                when(statement.getUpdateCount()).thenReturn(-1);

                try (Stream<String> results = withColumnLabels ? streamQuery.streamAllResultSets((Jdbc.BiResultExtractor<String>) (rs, labels) -> "value")
                        : streamQuery.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "value")) {
                    streamQuery.close();

                    final IllegalStateException failure = assertThrows(IllegalStateException.class, results::toList);
                    assertTrue(failure.getMessage().contains("already been closed"));
                }

                verify(statement, never()).execute();
                verify(statement, never()).getMoreResults();
                verify(statement).close();
            }
        }
    }

    @Test
    public void testRowStreamCountSkipAndArrayKeepCleanupFailuresSuppressed() throws SQLException {
        for (int terminalVariant = 0; terminalVariant < 3; terminalVariant++) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final SQLException readFailure = new SQLException("row read failed");
            final IllegalStateException closeFailure = new IllegalStateException("query close handler failed");
            final TestQuery streamQuery = new TestQuery(statement).onClose(() -> {
                throw closeFailure;
            });
            when(statement.executeQuery()).thenReturn(rs);
            when(rs.next()).thenThrow(readFailure);
            final int operation = terminalVariant;

            try (Stream<String> rows = streamQuery.stream((Jdbc.RowMapper<String>) row -> "value")) {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
                    switch (operation) {
                        case 0 -> rows.count();
                        case 1 -> rows.skip(2).toArray();
                        default -> rows.toArray(String[]::new);
                    }
                });

                assertSame(readFailure, thrown.getCause());
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            verify(rs).close();
            verify(statement).close();
            assertTrue(streamQuery.isClosed);
        }
    }

    @Test
    public void testRowStreamFailuresKeepCleanupSuppressed() throws SQLException {
        for (final boolean failWhileReading : new boolean[] { false, true }) {
            for (int mapperVariant = 0; mapperVariant < 4; mapperVariant++) {
                final PreparedStatement statement = mock(PreparedStatement.class);
                final ResultSet rs = mock(ResultSet.class);
                final SQLException readFailure = new SQLException("row read failed");
                final IllegalArgumentException mapperFailure = new IllegalArgumentException("row mapping failed");
                final IllegalStateException closeFailure = new IllegalStateException("query close handler failed");
                final AtomicInteger closeHandlerCalls = new AtomicInteger();
                final TestQuery streamQuery = new TestQuery(statement).onClose(() -> {
                    closeHandlerCalls.incrementAndGet();
                    throw closeFailure;
                });
                when(statement.executeQuery()).thenReturn(rs);
                when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));

                if (failWhileReading) {
                    when(rs.next()).thenThrow(readFailure);
                } else {
                    when(rs.next()).thenReturn(true, false);
                }

                final Jdbc.RowMapper<String> rowMapper = row -> {
                    throw mapperFailure;
                };
                final Jdbc.BiRowMapper<String> biRowMapper = (row, labels) -> {
                    throw mapperFailure;
                };

                try (Stream<String> rows = switch (mapperVariant) {
                    case 0 -> streamQuery.stream(rowMapper);
                    case 1 -> streamQuery.stream(biRowMapper);
                    case 2 -> streamQuery.stream(row -> true, rowMapper);
                    default -> streamQuery.stream((row, labels) -> true, biRowMapper);
                }) {
                    final RuntimeException thrown = assertThrows(RuntimeException.class, rows::toList);
                    if (failWhileReading) {
                        assertTrue(thrown instanceof UncheckedSQLException);
                        assertSame(readFailure, thrown.getCause());
                    } else {
                        assertSame(mapperFailure, thrown);
                    }
                    assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
                }

                verify(rs).close();
                verify(statement).close();
                assertEquals(1, closeHandlerCalls.get());
                assertTrue(streamQuery.isClosed);
            }
        }
    }

    @Test
    public void testRowStreamsRejectQueryClosedBeforeTraversal() throws SQLException {
        for (final boolean closeAfterExecution : new boolean[] { false, true }) {
            for (int mapperVariant = 0; mapperVariant < 4; mapperVariant++) {
                final PreparedStatement statement = mock(PreparedStatement.class);
                final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(closeAfterExecution);

                try (Stream<String> rows = switch (mapperVariant) {
                    case 0 -> streamQuery.stream((Jdbc.RowMapper<String>) rs -> "value");
                    case 1 -> streamQuery.stream((Jdbc.BiRowMapper<String>) (rs, labels) -> "value");
                    case 2 -> streamQuery.stream(rs -> true, rs -> "value");
                    default -> streamQuery.stream((rs, labels) -> true, (rs, labels) -> "value");
                }) {
                    streamQuery.close();

                    final IllegalStateException failure = assertThrows(IllegalStateException.class, rows::toList);
                    assertTrue(failure.getMessage().contains("already been closed"));
                }

                verify(statement, never()).getFetchDirection();
                verify(statement, never()).executeQuery();
                verify(statement).close();
            }
        }
    }

    @Test
    public void testRowStreamTerminalPathsRemainLazyAndCloseOnce() throws SQLException {
        for (final boolean closeAfterExecution : new boolean[] { false, true }) {
            for (int mapperVariant = 0; mapperVariant < 4; mapperVariant++) {
                for (int terminalVariant = 0; terminalVariant < 4; terminalVariant++) {
                    final PreparedStatement statement = mock(PreparedStatement.class);
                    final ResultSet rs = mock(ResultSet.class);
                    final AtomicInteger mappedRows = new AtomicInteger();
                    final AtomicInteger closeHandlerCalls = new AtomicInteger();
                    final TestQuery streamQuery = new TestQuery(statement).closeAfterExecution(closeAfterExecution).onClose(closeHandlerCalls::incrementAndGet);
                    when(statement.executeQuery()).thenReturn(rs);
                    when(rs.next()).thenReturn(true, true, true, false);
                    when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
                    final Jdbc.RowMapper<Integer> rowMapper = row -> mappedRows.incrementAndGet();
                    final Jdbc.BiRowMapper<Integer> biRowMapper = (row, labels) -> mappedRows.incrementAndGet();

                    try (Stream<Integer> rows = switch (mapperVariant) {
                        case 0 -> streamQuery.stream(rowMapper);
                        case 1 -> streamQuery.stream(biRowMapper);
                        case 2 -> streamQuery.stream(row -> true, rowMapper);
                        default -> streamQuery.stream((row, labels) -> true, biRowMapper);
                    }) {
                        Mockito.verifyNoInteractions(statement, rs);

                        switch (terminalVariant) {
                            case 0 -> assertEquals(3, rows.count());
                            case 1 -> assertArrayEquals(new Object[] { 3 }, rows.skip(2).toArray());
                            case 2 -> assertArrayEquals(new Integer[] { 1, 2, 3 }, rows.toArray(Integer[]::new));
                            default -> assertEquals(0, rows.limit(0).count());
                        }
                    }

                    assertEquals(terminalVariant == 3 ? 0 : 3, mappedRows.get());
                    verify(statement, times(terminalVariant == 3 ? 0 : 1)).executeQuery();
                    verify(rs, times(terminalVariant == 3 ? 0 : 4)).next();
                    verify(rs, times(terminalVariant == 3 ? 0 : 1)).close();
                    verify(statement, times(closeAfterExecution ? 1 : 0)).close();
                    assertEquals(closeAfterExecution ? 1 : 0, closeHandlerCalls.get());
                    assertEquals(closeAfterExecution, streamQuery.isClosed);
                    streamQuery.close();
                    verify(statement).close();
                    assertEquals(1, closeHandlerCalls.get());
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Dataset stream cancellation & metadata single-read checks
    // -------------------------------------------------------------------------

    private static PreparedStatement statementOf(final ResultSet rows) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        return statement;
    }

    @ParameterizedTest
    @Tag("2025")
    @ValueSource(strings = { "dataset", "biDataset", "list", "biList", "adapted", "class", "biClass" })
    void terminalCloseFromAnotherThreadDiscardsPartialResult(final String kind) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLXML shared = mock(SQLXML.class);
        final PreparedStatement statement = statementOf(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("payload");
        when(rows.getObject(1)).thenReturn(shared);
        final AtomicInteger delivered = new AtomicInteger();

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<?> results = switch (kind) {
                 case "dataset" -> pq.streamAllResultSets();
                 case "biDataset" -> pq.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET);
                 case "list" -> pq.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY.toRowMapper()));
                 case "biList" -> pq.streamAllResultSets(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY));
                 case "adapted" -> pq.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY.toRowMapper()).toBiResultExtractor());
                 case "class" -> pq.streamAllResultSets(Jdbc.ResultExtractor.toList(Object[].class));
                 default -> pq.streamAllResultSets(Jdbc.BiResultExtractor.toList(Object[].class));
             }) {
            when(rows.next()).thenReturn(true, true).thenAnswer(invocation -> {
                // Synchronize the close with the third driver call, without a timing assumption.
                closeOnAnotherThread(results);
                verify(rows, never()).close();
                return true;
            }).thenReturn(true, false);
            results.forEach(value -> delivered.incrementAndGet());
        }
        assertEquals(0, delivered.get());
        verify(rows, times(3)).next();
        verify(rows, times(2)).getObject(1);
        verify(shared).free();
        verify(rows).close();
        verify(statement).close();
    }

    @ParameterizedTest
    @Tag("2025")
    @ValueSource(strings = { "next", "count", "advance", "close" })
    void wholeResultLookaheadTransfersOwnershipOnlyOnNext(final String operation) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        final Blob bound = mock(Blob.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(bound, blob);
        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<Blob>> results = pq.streamAllResultSets(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB))) {
            pq.setBlob(1, bound);
            final ObjIteratorEx<List<Blob>> iterator = (ObjIteratorEx<List<Blob>>) Stream.iteratorWithoutCloseWarning(results);
            verify(rows, never()).next();
            assertTrue(iterator.hasNext());
            assertTrue(iterator.hasNext());
            verify(rows, times(3)).next();
            verify(blob, never()).free();
            switch (operation) {
                case "next" -> assertSame(blob, iterator.next().getLast());
                case "count" -> assertEquals(1, iterator.count());
                case "advance" -> iterator.advance(1);
                default -> results.close();
            }
            assertFalse(iterator.hasNext());
        }
        verify(bound, never()).free();
        verify(blob, times("next".equals(operation) ? 0 : 1)).free();
        verify(rows).close();
    }

    private static ResultSet beanRows(final String... labels) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        return rows;
    }

    @ParameterizedTest
    @CsvSource({ "query,close", "biQuery,close", "statement,close", "biStatement,close", "query,next", "biQuery,next", "statement,next", "biStatement,next",
            "query,advance", "biQuery,count" })
    void prefetchedBeanListsTransferHandlesOnlyOnNext(final String source, final String operation) throws SQLException {
        final ResultSet rows = beanRows("payload");
        final PreparedStatement statement = statementOf(rows);
        final Blob shared = mock(Blob.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(shared);

        try (Stream<List<Payload>> results = switch (source) {
            case "query" -> new PreparedQuery(statement).streamAllResultSets(Jdbc.ResultExtractor.toList(Payload.class));
            case "biQuery" -> new PreparedQuery(statement).streamAllResultSets(Jdbc.BiResultExtractor.toList(Payload.class));
            case "statement" -> JdbcUtil.streamAllResultSets(statement, Jdbc.ResultExtractor.toList(Payload.class));
            default -> JdbcUtil.streamAllResultSets(statement, Jdbc.BiResultExtractor.toList(Payload.class));
        }) {
            final ObjIteratorEx<List<Payload>> iterator = (ObjIteratorEx<List<Payload>>) Stream.iteratorWithoutCloseWarning(results);
            assertTrue(iterator.hasNext());
            assertTrue(iterator.hasNext());
            verify(rows, times(2)).getBlob(1);
            verify(shared, never()).free();
            switch (operation) {
                case "next" -> {
                    final List<Payload> delivered = iterator.next();
                    assertSame(shared, delivered.getFirst().payload());
                    assertSame(shared, delivered.getLast().payload());
                }
                case "advance" -> iterator.advance(1);
                case "count" -> assertEquals(1, iterator.count());
                default -> results.close();
            }
        }
        verify(shared, times("next".equals(operation) ? 0 : 1)).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @CsvSource({ "false,cancel", "true,cancel", "false,failure", "true,failure" })
    void incompleteBeanListsReleaseBothEarlierRowsAndThePendingRow(final boolean labels, final String stop) throws SQLException {
        final ResultSet rows = beanRows("payload", "other");
        final Blob complete = mock(Blob.class);
        final Blob pending = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(complete, pending);
        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<PairedPayload>> results = labels ? pq.streamAllResultSets(Jdbc.BiResultExtractor.toList(PairedPayload.class))
                     : pq.streamAllResultSets(Jdbc.ResultExtractor.toList(PairedPayload.class))) {
            // The second row has already acquired its first locator when its last getter is interrupted.
            when(rows.getBlob(2)).thenReturn(complete).thenAnswer(invocation -> {
                if ("failure".equals(stop)) {
                    throw failure;
                }
                closeOnAnotherThread(results);
                return pending;
            });
            final Iterator<List<PairedPayload>> iterator = Stream.iteratorWithoutCloseWarning(results);
            if ("failure".equals(stop)) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
            } else {
                assertFalse(iterator.hasNext());
            }
        }
        verify(rows, times(2)).next();
        verify(complete).free();
        verify(pending).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void discardingALaterBeanListPreservesBoundAndPreviouslyDeliveredHandles(final boolean labels) throws SQLException {
        final ResultSet first = beanRows("payload");
        final ResultSet second = beanRows("payload");
        final Blob input = mock(Blob.class);
        final Blob delivered = mock(Blob.class);
        final Blob owned = mock(Blob.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        when(first.next()).thenReturn(true, false);
        when(first.getBlob(1)).thenReturn(delivered);
        when(second.next()).thenReturn(true, true, true, false);
        when(second.getBlob(1)).thenReturn(input, delivered, owned);

        try (Stream<List<Payload>> results = labels ? query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Payload.class))
                : query.streamAllResultSets(Jdbc.ResultExtractor.toList(Payload.class))) {
            query.setBlob(1, input);
            final Iterator<List<Payload>> iterator = Stream.iteratorWithoutCloseWarning(results);
            assertTrue(iterator.hasNext());
            assertSame(delivered, iterator.next().getFirst().payload());
            assertTrue(iterator.hasNext());
        }
        verify(input, never()).free();
        verify(delivered, never()).free();
        verify(owned).free();
    }

    @Test
    void aBeanReadByTheFilterOnTheSameCursorStaysWithTheFilter() throws SQLException {
        final ResultSet rows = beanRows("payload");
        final Blob retained = mock(Blob.class);
        final Blob abandoned = mock(Blob.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(retained, abandoned);
        final Jdbc.BiRowMapper<Payload> mapper = Jdbc.BiRowMapper.to(Payload.class);
        final AtomicReference<Payload> saved = new AtomicReference<>();
        final Jdbc.BiRowFilter filter = (rs, labels) -> {
            saved.set(mapper.apply(rs, labels));
            return true;
        };

        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<Payload>> results = pq.streamAllResultSets(Jdbc.BiResultExtractor.toList(filter, mapper))) {
            assertTrue(Stream.iteratorWithoutCloseWarning(results).hasNext());
        }
        assertSame(retained, saved.get().payload());
        verify(retained, never()).free();
        verify(abandoned).free();
    }

    @Test
    void discardedNestedBeanStreamsCloseWithoutFreeingTheBoundLocator() throws Exception {
        final ResultSet rows = beanRows("nested.data");
        final Blob borrowed = mock(Blob.class);
        final Blob owned = mock(Blob.class);
        final InputStream first = mock(InputStream.class);
        final InputStream second = mock(InputStream.class);
        when(borrowed.getBinaryStream()).thenReturn(first);
        when(owned.getBinaryStream()).thenReturn(second);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(borrowed, owned);

        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<NestedPayload>> results = pq.streamAllResultSets(Jdbc.ResultExtractor.toList(NestedPayload.class))) {
            pq.setBlob(1, borrowed);
            assertTrue(Stream.iteratorWithoutCloseWarning(results).hasNext());
        }
        verify(first).close();
        verify(second).close();
        verify(borrowed, never()).free();
        verify(owned).free();
    }

    @Test
    void cleanupFailuresFromBeanHandlesPreserveTheOriginalReadFailure() throws SQLException {
        final ResultSet rows = beanRows("payload", "other");
        final Blob broken = mock(Blob.class);
        final Blob other = mock(Blob.class);
        final SQLException read = new SQLException("read");
        final SQLException release = new SQLException("release");
        when(rows.next()).thenReturn(true).thenThrow(read);
        when(rows.getBlob(1)).thenReturn(broken);
        when(rows.getBlob(2)).thenReturn(other);
        doThrow(release).when(broken).free();

        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<PairedPayload>> results = pq.streamAllResultSets(Jdbc.ResultExtractor.toList(PairedPayload.class))) {
            final Iterator<?> iterator = Stream.iteratorWithoutCloseWarning(results);
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, iterator::hasNext);
            assertSame(read, failure.getCause());
            // The stream adapts the checked read error before the iterator releases its buffered handles.
            assertEquals(List.of(release), List.of(failure.getSuppressed()));
        }
        verify(broken).free();
        verify(other).free();
    }

    @Test
    void prefetchedBuilderBeansProtectHandlesLentByCustomGettersEvenWhenAliased() throws SQLException {
        final ResultSet rows = beanRows("payload", "other");
        final Blob shared = mock(Blob.class);
        final Blob owned = mock(Blob.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(shared, owned);
        final var mapper = Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).get("other", (rs, i) -> shared).to(PairedPayload.class);
        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<List<PairedPayload>> results = pq.streamAllResultSets(Jdbc.BiResultExtractor.toList(mapper))) {
            assertTrue(Stream.iteratorWithoutCloseWarning(results).hasNext());
        }
        verify(shared, never()).free();
        verify(owned).free();
    }

    @ParameterizedTest
    @Tag("2025")
    @ValueSource(booleans = { false, true })
    void countingACancelledListStopsEvenWhenTheFilterRejectsEveryRow(final boolean labels) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Jdbc.RowFilter filter = row -> row.getBoolean(1);
        final var extractor = Jdbc.ResultExtractor.toList(filter, Jdbc.RowMapper.toDisposableObjArray());
        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<?> results = labels ? pq.streamAllResultSets(extractor.toBiResultExtractor()) : pq.streamAllResultSets(extractor)) {
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getBoolean(1)).thenAnswer(invocation -> {
                results.close();
                return false;
            });
            assertEquals(0, results.count());
        }
        verify(rows).next();
        verify(rows).getBoolean(1);
        verify(rows, never()).getObject(1);
        verify(rows).close();
    }

    @ParameterizedTest
    @Tag("2025")
    @ValueSource(strings = { "dataset", "biDataset", "list", "biList", "custom" })
    void closeDuringLabelLookupKeepsTheDriverFailurePrimary(final String kind) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException drain = new SQLException("deferred error");
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(rows.next()).thenReturn(true, false);
        final ResultSet cursor = ResultSetProxy.wrap(rows, false, () -> {
            rows.close();
            throw drain;
        });
        final Stream<ResultSet> source = Stream.of(cursor);
        try (Stream<?> results = switch (kind) {
            case "dataset" -> AbstractQuery.extractResults(source, Jdbc.ResultExtractor.TO_DATASET);
            case "biDataset" -> AbstractQuery.extractResults(source, Jdbc.BiResultExtractor.TO_DATASET);
            case "list" -> AbstractQuery.extractResults(source, Jdbc.ResultExtractor.toList(Object[].class));
            case "biList" -> AbstractQuery.extractResults(source, Jdbc.BiResultExtractor.toList(Object[].class));
            default -> AbstractQuery.extractResults(source, (rs, labels) -> rs.getInt(1));
        }) {
            when(metadata.getColumnLabel(1)).thenAnswer(invocation -> {
                results.close();
                return "id";
            });
            assertSame(drain, assertThrows(UncheckedSQLException.class, results::toList).getCause());
        }
        verify(metadata, never()).getColumnLabel(2);
        verify(rows, never()).getInt(1);
        verify(rows).close();
    }

    @Test
    @Tag("2025")
    void closeAfterLookaheadPreservesHandleAndSourceFailures() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        final SQLException free = new SQLException("free");
        final RuntimeException close = new IllegalStateException("close");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(blob);
        Mockito.doThrow(free).when(blob).free();
        final Stream<ResultSet> source = Stream.of(rows).onClose(() -> {
            throw close;
        });
        try (Stream<List<Blob>> results = AbstractQuery.extractResults(source, Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB))) {
            assertTrue(Stream.iteratorWithoutCloseWarning(results).hasNext());
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, results::close);
            assertSame(free, failure.getCause());
            assertEquals(List.of(close), List.of(failure.getSuppressed()));
        }
        verify(blob).free();
    }

    @Test
    @Tag("2025")
    void cancellationCannotSwallowAnExceptionFromTheMapper() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final NoSuchElementException failure = new NoSuchElementException("user callback");
        when(rows.next()).thenReturn(true, false);
        try (PreparedQuery pq = new PreparedQuery(statementOf(rows));
             Stream<?> results = pq.streamAllResultSets(Jdbc.ResultExtractor.toList(row -> row.getInt(1)))) {
            when(rows.getInt(1)).thenAnswer(invocation -> {
                results.close();
                throw failure;
            });
            assertSame(failure, assertThrows(NoSuchElementException.class, results::toList));
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,next", "true,next", "false,column", "true,column", "false,end", "true,end" })
    void closingDuringDatasetReadStopsFetchingAndReleasesPartialRows(final boolean withLabels, final String stage) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final PreparedStatement statement = statementOf(rows);
        final SQLXML shared = mock(SQLXML.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("firstCol");
        when(metadata.getColumnLabel(2)).thenReturn("secondCol");

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Dataset> stream = withLabels ? pq.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET) : pq.streamAllResultSets()) {
            when(rows.next()).thenReturn(true).thenAnswer(invocation -> {
                if (!stage.equals("column")) {
                    stream.close();
                }
                return !stage.equals("end");
            }).thenReturn(false);
            when(rows.getObject(1)).thenReturn(shared).thenAnswer(invocation -> {
                stream.close();
                return shared;
            });

            final Iterator<Dataset> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, times(2)).next();
            verify(rows, times(stage.equals("column") ? 2 : 1)).getObject(1);
            verify(rows).getObject(2);
            verify(shared).free();
            verify(rows).close();
            verify(statement).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "metadata", "count", "label", "name" })
    void biDatasetStream_closingDuringMetadataStopsBeforeAnyRowIsRead(final String stage) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final PreparedStatement statement = statementOf(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Dataset> stream = pq.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET)) {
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
    @ValueSource(strings = { "metadata", "count", "label", "name" })
    void resultExtractorToDatasetStopsBeforeReadingAnyRowWhenClosedDuringMetadata(final String stage) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final PreparedStatement statement = statementOf(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Dataset> stream = pq.streamAllResultSets()) {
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
            verify(rows, never()).next();
            verify(rows).close();
            verify(statement).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void biDatasetStream_anOpenStreamReadsTheMetadataOnce(final boolean viaQuery) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(rows.getObject(1)).thenReturn(7);

        final List<Dataset> datasets;
        if (viaQuery) {
            try (PreparedQuery pq = new PreparedQuery(statementOf(rows))) {
                datasets = pq.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET).toList();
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
            verify(metadata, times(1)).getColumnCount();
        }
    }

    @Test
    void wrapResultSetIteratorClosesIteratorWhenClosed() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getUpdateCount()).thenReturn(-1);
        final AtomicBoolean closed = new AtomicBoolean();
        try (PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false)) {
            final ObjIteratorEx<ResultSet> iter = new ObjIteratorEx<>() {
                @Override
                public boolean hasNext() {
                    return false;
                }

                @Override
                public ResultSet next() {
                    throw new NoSuchElementException();
                }

                @Override
                public void closeResource() {
                    closed.set(true);
                }
            };
            try (Stream<ResultSet> s = pq.wrapResultSetIterator(iter)) {
                assertNotNull(s);
            }
            assertTrue(closed.get());
        }
    }

    // -------------------------------------------------------------------------
    // Reused streaming drain behavior
    // -------------------------------------------------------------------------

    @Test
    void reusedStreamingStatement_isNotAdvancedAgainAfterTheStreamingDrain() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rs1 = mockSimpleResultSet();
        final ResultSet rs2 = mockSimpleResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2);
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        query.closeAfterExecution(false);

        final Tuple2<String, String> results = query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        assertEquals("first", results._1);
        assertEquals("second", results._2);
        verify(preparedStatement, times(2)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        verify(rs2, atLeastOnce()).next();
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    @Test
    void retriedStreamingCountFailure_keepsFinalCursorCloseFailureAfterUnwrapping() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rows = mockSimpleResultSet();
        final SQLException read = new SQLException("update count");
        final SQLException retry = new SQLException("update count retry");
        final AssertionError close = new AssertionError("last cursor");
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rows);
        when(preparedStatement.getMoreResults()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenThrow(read, retry);
        doThrow(close).when(rows).close();

        try (var reusable = query.closeAfterExecution(false)) {
            assertSame(read, assertThrows(SQLException.class, () -> reusable.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second")));
            assertArrayEquals(new Throwable[] { retry }, read.getSuppressed());
            assertArrayEquals(new Throwable[] { close }, retry.getSuppressed());
            verify(preparedStatement, times(2)).getUpdateCount();
            verify(rows).close();
            assertFalse(reusable.isClosed);
        }
        verify(preparedStatement).close();
    }

    @Test
    void reusedNonStreamingStatement_isStillDrained() throws SQLException {
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData databaseMetaData = mock(DatabaseMetaData.class);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.supportsMultipleOpenResults()).thenReturn(false);
        final ResultSet rs1 = mockSimpleResultSet();
        final ResultSet rs2 = mockSimpleResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2);
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        final Tuple2<String, String> results = query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        assertEquals("first", results._1);
        assertEquals("second", results._2);
        verify(preparedStatement, times(2)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    @Test
    void streamingStatementClosedAfterExecution_isNotDrained() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rs1 = mockSimpleResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1);
        when(preparedStatement.getMoreResults()).thenReturn(false);

        query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        verify(preparedStatement, times(1)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        verify(preparedStatement).close();
    }

    private void mockConnectorJStreaming() throws SQLException {
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData databaseMetaData = mock(DatabaseMetaData.class);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.getDriverName()).thenReturn("MySQL Connector/J");
        when(preparedStatement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(preparedStatement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(preparedStatement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet mockSimpleResultSet() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("c");
        return rs;
    }

    // -------------------------------------------------------------------------
    // Cross-thread stream close & concurrency
    // -------------------------------------------------------------------------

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

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = allResults ? pq.streamAllResultSets(rs -> rs.next() ? rs.getInt(1) : null) : pq.stream(rs -> rs.getInt(1))) {
            when(rows.getInt(1)).thenAnswer(invocation -> {
                closeOnAnotherThread(stream);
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

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = allResults ? pq.streamAllResultSets(rs -> 1) : pq.stream(rs -> 1)) {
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aCloseLeftToAFinishedTraversalIsPerformedByTheNextCall(final boolean directNext) throws Exception {
        final AtomicInteger sourceCloses = new AtomicInteger();
        final ObjIteratorEx<Integer> traversal = newQueryIterator();
        final Stream<Integer> stream = wrapQueryIterator(traversal, Stream.of(1, 2, 3).onClose(sourceCloses::incrementAndGet));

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
            assertFalse(self.get().hasNext());
            assertEquals(0, sourceCloses.get());
            return value * 10;
        }).onClose(sourceCloses::incrementAndGet);
        outer.set(wrapQueryIterator(traversal, source));

        assertEquals(10, traversal.next());
        assertEquals(1, sourceCloses.get());
        assertFalse(traversal.hasNext());
        assertEquals(1, sourceCloses.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void concurrentCloseDoesNotRaceWithResultSetRowIterator(final boolean useBiMapper) throws Exception {
        for (int trial = 0; trial < 20; trial++) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final ResultSetMetaData meta = mock(ResultSetMetaData.class);
            final AtomicInteger rowIdx = new AtomicInteger();
            when(stmt.executeQuery()).thenReturn(rows);
            when(rows.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(1);
            when(meta.getColumnLabel(1)).thenReturn("v");
            when(rows.next()).thenAnswer(inv -> rowIdx.incrementAndGet() <= 500);
            when(rows.getInt(1)).thenAnswer(inv -> rowIdx.get());

            final AtomicBoolean started = new AtomicBoolean();
            final AtomicReference<Throwable> closerErr = new AtomicReference<>();
            final AtomicReference<Throwable> readerErr = new AtomicReference<>();

            try (PreparedQuery pq = new PreparedQuery(stmt);
                 Stream<Integer> stream = useBiMapper ? pq.stream((rs, labels) -> true, (rs, labels) -> rs.getInt(1))
                         : pq.stream(rs -> true, rs -> rs.getInt(1))) {
                final Thread closer = new Thread(() -> {
                    while (!started.get()) {
                        Thread.onSpinWait();
                    }
                    try {
                        stream.close();
                    } catch (final Throwable t) {
                        closerErr.set(t);
                    }
                }, "stream-closer");
                closer.start();

                try {
                    final Iterator<Integer> iter = Stream.iteratorWithoutCloseWarning(stream);
                    while (iter.hasNext()) {
                        started.set(true);
                        iter.next();
                    }
                } catch (final Throwable t) {
                    readerErr.set(t);
                } finally {
                    started.set(true);
                    closer.join();
                }

                assertNull(closerErr.get());
                assertTrue(readerErr.get() == null || readerErr.get() instanceof NoSuchElementException, () -> "Unexpected reader error: " + readerErr.get());
                verify(rows, times(1)).close();
                verify(stmt, times(1)).close();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjIteratorEx<Integer> newQueryIterator() throws Exception {
        final Class<?> cls = Class.forName(AbstractQuery.class.getName() + "$QueryIterator");
        final Constructor<?> constructor = cls.getDeclaredConstructor(Jdbc.ResultShape.class, AbstractQuery.class);
        constructor.setAccessible(true);
        return (ObjIteratorEx<Integer>) constructor.newInstance(Jdbc.ResultShape.OTHER, null);
    }

    @SuppressWarnings("unchecked")
    private static Stream<Integer> wrapQueryIterator(final ObjIteratorEx<Integer> traversal, final Stream<Integer> source) throws Exception {
        final Method wrap = traversal.getClass().getDeclaredMethod("wrap", Stream.class);
        wrap.setAccessible(true);
        return (Stream<Integer>) wrap.invoke(traversal, source);
    }

    private static void setTraversing(final ObjIteratorEx<Integer> traversal, final boolean value) throws Exception {
        final Field traversingThread = traversal.getClass().getDeclaredField("traversingThread");
        traversingThread.setAccessible(true);
        traversingThread.set(traversal, value ? new Thread("query-stream-traversal") : null);
    }

    // -------------------------------------------------------------------------
    // Stream iterator lifecycle & cleanup interrupt preservation
    // -------------------------------------------------------------------------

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
        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = multiple ? pq.streamAllResultSets((row, labels) -> row.getInt(1)) : pq.stream((row, labels) -> row.getInt(1))) {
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false)) {
            final Iterator<Integer> iterator;
            try (Stream<Integer> stream = allResults ? pq.streamAllResultSets(rs -> 1) : pq.stream(rs -> 1)) {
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

        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = allResults ? pq.streamAllResultSets(rs -> rs.next() ? rs.getInt(1) : null) : pq.stream(rs -> rs.getInt(1))) {
            when(rows.getInt(1)).thenAnswer(invocation -> {
                stream.close();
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> stream = allResults ? pq.streamAllResultSets(rs -> 1) : pq.stream(rs -> 1)) {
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = pq.streamAllResultSets(row -> 1)) {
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = viaQuery ? pq.streamAllResultSets(extractor) : JdbcUtil.streamAllResultSets(statement, extractor)) {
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false);
             Stream<Integer> results = viaQuery ? pq.streamAllResultSets(extractor) : JdbcUtil.streamAllResultSets(statement, extractor)) {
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
        try (CallableQuery cq = new CallableQuery(statement).closeAfterExecution(autoClose);
             Stream<Integer> results = stage.equals("metadata") ? cq.stream((row, labels) -> row.getInt(1))
                     : cq.stream(row -> row.getBoolean(1), row -> row.getInt(1))) {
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
        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = pq.stream(rs -> rs.getInt(1))) {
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
        try (PreparedQuery pq = new PreparedQuery(statement);
             Stream<Integer> stream = pq.stream(rs -> rs.getInt(1))) {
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

        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false)) {
            try (Stream<Integer> stream = switch (overload) {
                case 0 -> pq.stream(rs -> rs.getInt(1));
                case 1 -> pq.stream((rs, labels) -> rs.getInt(labels.size()));
                case 2 -> pq.stream(rs -> true, rs -> rs.getInt(1));
                default -> pq.stream((rs, labels) -> labels.size() == 1, (rs, labels) -> rs.getInt(1));
            }) {
                final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(stream);
                verify(statement, never()).executeQuery();
                assertEquals(42, iterator.next());
                assertFalse(iterator.hasNext());
                verify(first).close();
                verify(statement, never()).close();
            }

            verify(first).close();
            try (Stream<Integer> stream = pq.stream(rs -> rs.getInt(1))) {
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
        try (PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(false)) {
            final Iterator<Integer> iterator;
            try (Stream<Integer> stream = pq.stream(rs -> rs.getInt(1))) {
                iterator = Stream.iteratorWithoutCloseWarning(stream);
                assertTrue(iterator.hasNext());
            }

            verify(rows).close();
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, never()).getInt(1);
        }
    }

    @Test
    void streamMappingFailurePreservesInterruptFromCloseHandler() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        final InterruptedException cleanup = new InterruptedException("cleanup");
        final IllegalStateException mapping = new IllegalStateException("mapping");
        final PreparedQuery pq = new PreparedQuery(stmt).onClose(() -> throwUndeclared(cleanup));

        try {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> pq.stream(row -> {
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
        try (PreparedQuery pq = new PreparedQuery(stmt);
             Stream<Integer> stream = pq.stream(row -> 1)) {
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

        try (PreparedQuery pq = new PreparedQuery(stmt);
             Stream<Integer> stream = pq.stream(mapper);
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

    @Test
    void concurrentStreamCloseCancelsRejectingRowFilterImmediately() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);

        final AtomicInteger nextCalls = new AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 100);

        final CountDownLatch enteredFilter = new CountDownLatch(1);
        final CountDownLatch closeReturned = new CountDownLatch(1);
        final AtomicInteger filterCalls = new AtomicInteger();
        final AtomicReference<Throwable> closerError = new AtomicReference<>();

        final Stream<Object> stream = JdbcUtil.prepareQuery(ds, "SELECT 1").stream(r -> {
            if (filterCalls.incrementAndGet() == 1) {
                enteredFilter.countDown();
                try {
                    assertTrue(closeReturned.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false;
        }, r -> r.getObject(1));

        final Thread closer = new Thread(() -> {
            try {
                assertTrue(enteredFilter.await(5, TimeUnit.SECONDS));
                stream.close();
            } catch (final Throwable t) {
                closerError.set(t);
            } finally {
                closeReturned.countDown();
            }
        });
        closer.start();

        assertFalse(stream.iterator().hasNext());
        closer.join(5000);
        assertNull(closerError.get());
        assertEquals(1, filterCalls.get(), "Rejecting filter must stop immediately after concurrent close");
        assertEquals(1, nextCalls.get(), "ResultSet.next() must not keep scanning after concurrent close");
        verify(rs).close();
        verify(ps).close();
        verify(conn).close();
    }

    @Test
    void concurrentStreamCloseCancelsRejectingBiRowFilterImmediately() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("v");

        final AtomicInteger nextCalls = new AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 100);

        final CountDownLatch enteredFilter = new CountDownLatch(1);
        final CountDownLatch closeReturned = new CountDownLatch(1);
        final AtomicInteger filterCalls = new AtomicInteger();
        final AtomicReference<Throwable> closerError = new AtomicReference<>();

        final Stream<Map<String, Object>> stream = JdbcUtil.prepareQuery(ds, "SELECT 1 AS v").stream((r, labels) -> {
            if (filterCalls.incrementAndGet() == 1) {
                enteredFilter.countDown();
                try {
                    assertTrue(closeReturned.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false;
        }, Jdbc.BiRowMapper.TO_MAP);

        final Thread closer = new Thread(() -> {
            try {
                assertTrue(enteredFilter.await(5, TimeUnit.SECONDS));
                stream.close();
            } catch (final Throwable t) {
                closerError.set(t);
            } finally {
                closeReturned.countDown();
            }
        });
        closer.start();

        assertFalse(stream.iterator().hasNext());
        closer.join(5000);
        assertNull(closerError.get());
        assertEquals(1, filterCalls.get());
        assertEquals(1, nextCalls.get());
        verify(rs).close();
        verify(ps).close();
        verify(conn).close();
    }

    @Test
    void directNextAtEofAfterReadingRowThrowsNoSuchElementException() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(1)).thenReturn("only");

        try (Stream<String> stream = new PreparedQuery(ps).stream(r -> r.getString(1))) {
            final Iterator<String> it = stream.iterator();
            assertEquals("only", it.next());
            final NoSuchElementException ex = assertThrows(NoSuchElementException.class, it::next);
            assertEquals("No further query result", ex.getMessage());
        }

        verify(rs).close();
        verify(ps).close();
    }

    @Test
    void directNextBeforeOpeningReportsClosedVsEmptyStream() throws SQLException {
        final PreparedStatement psClosed = mock(PreparedStatement.class);
        final Stream<String> closedStream = new PreparedQuery(psClosed).stream(r -> r.getString(1));
        final Iterator<String> closedIt = Stream.iteratorWithoutCloseWarning(closedStream);
        closedStream.close();
        final NoSuchElementException closedEx = assertThrows(NoSuchElementException.class, closedIt::next);
        assertEquals("Query stream is closed", closedEx.getMessage());
        verify(psClosed).close();

        final PreparedStatement psEmpty = mock(PreparedStatement.class);
        final ResultSet rsEmpty = mock(ResultSet.class);
        when(psEmpty.executeQuery()).thenReturn(rsEmpty);
        when(rsEmpty.next()).thenReturn(false);
        try (Stream<String> emptyStream = new PreparedQuery(psEmpty).stream(r -> r.getString(1))) {
            final Iterator<String> emptyIt = Stream.iteratorWithoutCloseWarning(emptyStream);
            final NoSuchElementException emptyEx = assertThrows(NoSuchElementException.class, emptyIt::next);
            assertEquals("No further query result", emptyEx.getMessage());
        }
        verify(rsEmpty).close();
        verify(psEmpty).close();
    }

    @Test
    void reentrantNextAfterClosingInsideMapperThrowsStreamClosed() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);

        final AtomicReference<Stream<String>> streamRef = new AtomicReference<>();
        final AtomicReference<Iterator<String>> iterRef = new AtomicReference<>();
        final AtomicReference<NoSuchElementException> innerFailure = new AtomicReference<>();

        final Stream<String> stream = new PreparedQuery(ps).stream(r -> {
            streamRef.get().close();
            innerFailure.set(assertThrows(NoSuchElementException.class, () -> iterRef.get().next()));
            return "mapped";
        });
        streamRef.set(stream);

        try (stream) {
            final Iterator<String> it = Stream.iteratorWithoutCloseWarning(stream);
            iterRef.set(it);
            assertEquals("mapped", it.next());
        }

        assertNotNull(innerFailure.get());
        assertEquals("Query stream is closed", innerFailure.get().getMessage());
        verify(rs).close();
        verify(ps).close();
    }

    @Test
    void deferredCloseFailureWithNullMappedValueDoesNotAttemptRelease() throws SQLException {
        // Case 1: mixed != null && value == null
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData md = mock(ResultSetMetaData.class);
            when(ps.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(md);
            when(md.getColumnCount()).thenReturn(1);
            when(md.getColumnLabel(1)).thenReturn("name");
            when(rs.next()).thenReturn(true, false);

            final IllegalStateException closeFailure = new IllegalStateException("deferred close failed (mixed)");
            final AtomicReference<Stream<Object>> streamRef = new AtomicReference<>();
            final Jdbc.ColumnGetter<Object> getter = (r, index) -> {
                streamRef.get().close();
                return null;
            };
            final Jdbc.BiRowMapper<Object> mixedMapper = Jdbc.BiRowMapper.builder().get("name", getter).to(Object.class);
            assertTrue(mixedMapper instanceof Jdbc.MixedColumns);

            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });
            try (Stream<Object> stream = pq.stream(mixedMapper)) {
                streamRef.set(stream);
                assertSame(closeFailure, assertThrows(IllegalStateException.class, stream::toList));
            }
            verify(rs).close();
            verify(ps).close();
        }

        // Case 2: mixed == null && shape != ResultShape.OTHER && value == null
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            when(ps.executeQuery()).thenReturn(rs);
            when(rs.next()).thenReturn(true, false);

            final IllegalStateException closeFailure = new IllegalStateException("deferred close failed (owned)");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });
            try (Stream<Object> stream = pq.stream(Jdbc.Columns.ColumnOne.GET_OBJECT)) {
                when(rs.getObject(1)).thenAnswer(inv -> {
                    stream.close();
                    return null;
                });
                assertSame(closeFailure, assertThrows(IllegalStateException.class, stream::toList));
            }
            verify(rs).close();
            verify(ps).close();
        }
    }

    @Test
    void streamAllResultSetsWithPriorHandleTrackerHandlesNullExtractedResult() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ps.execute()).thenReturn(true);
        when(ps.getResultSet()).thenReturn(rs);
        when(ps.getMoreResults()).thenReturn(false);
        when(ps.getUpdateCount()).thenReturn(-1);

        final Jdbc.OwnedResultExtractor<Object> nullExtractor = r -> null;
        try (Stream<Object> stream = new PreparedQuery(ps).streamAllResultSets(nullExtractor)) {
            final List<Object> results = stream.toList();
            assertEquals(1, results.size());
            assertNull(results.getFirst());
        }

        verify(rs).close();
        verify(ps).close();
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }
}
