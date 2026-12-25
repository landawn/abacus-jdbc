package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

class JdbcUtilStreamTest extends JdbcUtilTestSupport {

    @Test
    void filteredStreamValidatesArgumentsBeforeReadingTheCursor() {
        final Jdbc.RowFilter filter = rs -> true;
        final RowMapper<Object> mapper = rs -> rs.getObject(1);
        final ResultSet rs = mock(ResultSet.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.stream((ResultSet) null, filter, mapper));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.stream(rs, null, mapper));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.stream(rs, filter, null));
        verifyNoInteractions(rs);
    }

    @Test
    void arrayPagesStopBeforeTheFirstEmptyArray() throws SQLException {
        doThrow(new java.sql.SQLFeatureNotSupportedException()).when(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        when(mockResultSet.next()).thenReturn(true, false);
        final Jdbc.ResultExtractor<int[]> extractor = rs -> rs.next() ? new int[] { 7 } : new int[0];

        // Bound the stream so a regression cannot leave the test querying empty pages forever.
        final List<int[]> pages = JdbcUtil.queryByPage(mockConnection, "SELECT 7", 1, (query, previous) -> {
        }, extractor).limit(3).toList();

        assertEquals(1, pages.size());
        assertEquals(7, pages.getFirst()[0]);
        assertFalse(JdbcUtil.isNotEmptyResult(new String[0]));
        assertTrue(JdbcUtil.isNotEmptyResult(new String[] { null }));
    }

    @Test
    public void testStream() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L, 2L);
        when(mockResultSet.getObject(2)).thenReturn("John", "Jane");

        Stream<Object[]> stream = JdbcUtil.stream(mockResultSet);
        List<Object[]> list = stream.toList();

        assertEquals(2, list.size());
        assertEquals(1L, list.get(0)[0]);
        assertEquals("John", list.get(0)[1]);
    }

    @Test
    public void testStreamWithTargetClass() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString(1)).thenReturn("test");

        Stream<String[]> stream = JdbcUtil.stream(mockResultSet, String[].class);
        List<String[]> list = stream.toList();

        assertEquals(1, list.size());
    }

    @Test
    public void testStreamWithRowMapper() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getLong(1)).thenReturn(1L, 2L);

        RowMapper<Long> mapper = rs -> rs.getLong(1);
        Stream<Long> stream = JdbcUtil.stream(mockResultSet, mapper);
        List<Long> list = stream.toList();

        assertEquals(2, list.size());
        assertEquals(1L, list.get(0));
        assertEquals(2L, list.get(1));
    }

    @Test
    public void testStreamWithColumnIndex() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2");
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");

        Stream<String> stream = JdbcUtil.stream(mockResultSet, 1);
        List<String> list = stream.toList();

        assertEquals(2, list.size());
        assertEquals("val1", list.get(0));
        assertEquals("val2", list.get(1));
    }

    @Test
    public void testStreamWithColumnName() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("value");
        when(mockResultSet.findColumn("name")).thenReturn(1);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("name");

        Stream<String> stream = JdbcUtil.stream(mockResultSet, "name");
        List<String> list = stream.toList();

        assertEquals(1, list.size());
    }

    @Tag("integration")
    @Test
    public void testStreamWithColumnLabel_EarlierColumnNameDoesNotShadowTheLabel() throws SQLException {
        // Column 1's underlying name equals column 2's alias: the stream must read the column that getObject(label) reads.
        try (Connection conn = JdbcUtil.createConnection("jdbc:h2:mem:streamLabelShadow" + System.nanoTime(), "sa", "")) {
            JdbcUtil.execute(conn, "CREATE TABLE person (first_name VARCHAR(20), last_name VARCHAR(20))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO person VALUES ('Ann', 'Lee')");

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT first_name AS given, last_name AS first_name FROM person");
                 Stream<String> values = JdbcUtil.stream(rs, "first_name")) {
                assertEquals(List.of("Lee"), values.toList());
            }
        }
    }

    @Test
    public void testStreamWithColumnLabel_FindColumnUnsupported_MatchesLabelsBeforeNames() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.findColumn("first_name")).thenThrow(new SQLException("findColumn unsupported"));
        when(mockResultSet.getObject(1)).thenReturn("Ann");
        when(mockResultSet.getObject(2)).thenReturn("Lee");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("given");
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("first_name");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("first_name");
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("last_name");

        try (Stream<String> values = JdbcUtil.stream(mockResultSet, "first_name")) {
            assertEquals(List.of("Lee"), values.toList());
        }
    }

    @Test
    public void teststreamAllResultSets() throws SQLException {
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getMoreResults()).thenReturn(false);
        when(mockStatement.getUpdateCount()).thenReturn(-1);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col");
        when(mockResultSet.next()).thenReturn(false);

        Stream<Dataset> stream = JdbcUtil.streamAllResultSets(mockStatement);
        List<Dataset> list = stream.toList();

        assertNotNull(list);
        // The statement has one result set and getMoreResults returns false, so exactly one Dataset
        assertEquals(1, list.size(), "should yield one Dataset for a single result set");
        // The single result set had no rows
        assertEquals(0, list.get(0).size(), "the single Dataset should be empty");
    }

    @Test
    public void testStreamAllResultSets_multipleResultSets() throws SQLException {
        // Simulate a stored procedure returning two result sets.
        // The second ResultSet is a separate mock.
        ResultSet mockResultSet2 = mock(ResultSet.class);
        ResultSetMetaData mockResultSetMetaData2 = mock(ResultSetMetaData.class);

        // First result set: one row with column "a"
        when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("a");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("row1");

        // Second result set: one row with column "b"
        when(mockResultSet2.getMetaData()).thenReturn(mockResultSetMetaData2);
        when(mockResultSetMetaData2.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData2.getColumnLabel(1)).thenReturn("b");
        when(mockResultSet2.next()).thenReturn(true, false);
        when(mockResultSet2.getObject(1)).thenReturn("row2");

        // First call: getResultSet() returns mockResultSet (first result set is current)
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        // After next() consumes the first RS, getMoreResults(KEEP_CURRENT_RESULT) returns true (second RS available)
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        // When hasNext() is called for the second RS, getResultSet() returns mockResultSet2
        when(mockStatement.getResultSet()).thenReturn(mockResultSet, mockResultSet2);
        // After consuming the second RS, getMoreResults(KEEP_CURRENT_RESULT) returns false; getUpdateCount() == -1
        when(mockStatement.getUpdateCount()).thenReturn(-1);

        Stream<Dataset> stream = JdbcUtil.streamAllResultSets(mockStatement);
        List<Dataset> list = stream.toList();

        assertEquals(2, list.size(), "should yield two Datasets for two result sets");
        assertEquals(1, list.get(0).size(), "first Dataset should have one row");
        assertEquals(1, list.get(1).size(), "second Dataset should have one row");
    }

    @ParameterizedTest
    @CsvSource({ "true,true", "true,false", "false,true", "false,false" })
    void streamedDatasetCursorFailureHonorsExtractorOwnership(final boolean labels, final boolean builtIn) throws SQLException {
        final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
        final SQLException drain = new SQLException("drain");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
        final ResultSet cursor = ResultSetProxy.wrap(mockResultSet, false, () -> {
            throw drain;
        });
        final Jdbc.ResultExtractor<Dataset> single = builtIn ? Jdbc.ResultExtractor.TO_DATASET : JdbcUtil::extractData;
        final Jdbc.BiResultExtractor<Dataset> bi = builtIn ? Jdbc.BiResultExtractor.TO_DATASET : (rs, names) -> JdbcUtil.extractData(rs);

        try (Stream<Dataset> results = labels ? AbstractQuery.extractResults(Stream.of(cursor), bi) : AbstractQuery.extractResults(Stream.of(cursor), single)) {
            assertSame(drain, assertThrows(UncheckedSQLException.class, results::toList).getCause());
        }
        verify(mockResultSet).getObject(1);
        verify(handle, org.mockito.Mockito.times(builtIn ? 1 : 0)).free();
    }

    @ParameterizedTest
    @CsvSource({ "true,true", "true,false", "false,true", "false,false" })
    void streamedDatasetDeferredCloseFailureHonorsExtractorOwnership(final boolean labels, final boolean builtIn) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final IllegalStateException close = new IllegalStateException("close");
        final AtomicReference<Stream<Dataset>> active = new AtomicReference<>();
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
            // Traversal defers the physical close until the in-flight extraction has returned.
            active.get().close();
            return handle;
        });
        final Stream<ResultSet> source = Stream.of(mockResultSet).onClose(() -> {
            throw close;
        });
        final Jdbc.ResultExtractor<Dataset> single = builtIn ? Jdbc.ResultExtractor.TO_DATASET : JdbcUtil::extractData;
        final Jdbc.BiResultExtractor<Dataset> bi = builtIn ? Jdbc.BiResultExtractor.TO_DATASET : (rs, names) -> JdbcUtil.extractData(rs);

        try (Stream<Dataset> results = labels ? AbstractQuery.extractResults(source, bi) : AbstractQuery.extractResults(source, single)) {
            active.set(results);
            assertSame(close, assertThrows(IllegalStateException.class, results::toList));
        }
        verify(mockResultSet).close();
        verify(handle, org.mockito.Mockito.times(builtIn ? 1 : 0)).free();
    }

    @ParameterizedTest
    @CsvSource({ "true,true", "true,false", "false,true", "false,false" })
    void streamedListExtractorsReleaseRowsLostDuringClose(final boolean labels, final boolean deferred) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final IllegalStateException close = new IllegalStateException("close");
        final SQLException drain = new SQLException("drain");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        final ResultSet cursor = deferred ? mockResultSet : ResultSetProxy.wrap(mockResultSet, false, () -> {
            throw drain;
        });
        final Stream<ResultSet> source = Stream.of(cursor).onClose(() -> {
            if (deferred) {
                throw close;
            }
        });

        try (Stream<List<Object[]>> results = labels ? AbstractQuery.extractResults(source, Jdbc.BiResultExtractor.toList(Object[].class))
                : AbstractQuery.extractResults(source, Jdbc.ResultExtractor.toList(Object[].class))) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                if (deferred) {
                    results.close();
                }
                return handle;
            });
            if (deferred) {
                assertSame(close, assertThrows(IllegalStateException.class, results::toList));
            } else {
                assertSame(drain, assertThrows(UncheckedSQLException.class, results::toList).getCause());
            }
        }
        verify(handle).free();
    }

    @Test
    void streamAllResultSets_biExtractor_receivesEachCursorsOwnLabelsAndClosesIt() throws SQLException {
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData secondMetadata = mock(ResultSetMetaData.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(second.getMetaData()).thenReturn(secondMetadata);
        when(secondMetadata.getColumnCount()).thenReturn(2);
        when(secondMetadata.getColumnLabel(1)).thenReturn("name");
        when(secondMetadata.getColumnLabel(2)).thenReturn("score");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString(1)).thenReturn("17");
        when(second.next()).thenReturn(true, false);
        when(second.getString(1)).thenReturn("Ada");
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockStatement.getResultSet()).thenReturn(mockResultSet, second);
        when(mockStatement.getMoreResults()).thenReturn(true, false);
        when(mockStatement.getUpdateCount()).thenReturn(-1);

        try (Stream<String> stream = JdbcUtil.streamAllResultSets(mockStatement, (rs, labels) -> {
            assertTrue(rs.next());
            return String.join(",", labels) + "=" + rs.getString(1);
        })) {
            verify(mockStatement, never()).getResultSet();
            assertEquals(List.of("id=17", "name,score=Ada"), stream.toList());
        }
        verify(mockResultSet).close();
        verify(second).close();
        verify(mockStatement, never()).close();
    }

    // The public stream API over the deferred-advance fallback extracts every result set before advancing past it.
    @Test
    public void testStreamAllResultSets_KeepCurrentResultRejected_ExtractsEveryResultSet() throws SQLException {
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs1.next()).thenReturn(true, false);
        when(rs2.next()).thenReturn(true, true, false);
        when(mockStatement.getResultSet()).thenReturn(rs1, rs2);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(new SQLException("This operation is not supported."));
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenReturn(false);
        when(mockStatement.getMoreResults()).thenReturn(true, false);
        when(mockStatement.getUpdateCount()).thenReturn(-1);

        try (Stream<Integer> rowCounts = JdbcUtil.streamAllResultSets(mockStatement, (Jdbc.ResultExtractor<Integer>) rs -> {
            int count = 0;

            while (rs.next()) {
                count++;
            }

            return count;
        })) {
            assertEquals(List.of(1, 2), rowCounts.toList());
        }

        verify(mockStatement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
    }

    @Test
    public void testStreamAllResultSets_EarlyCloseDoesNotPrefetchAnotherResultSet() throws SQLException {
        final ResultSet secondResultSet = mock(ResultSet.class);

        when(mockStatement.getResultSet()).thenReturn(mockResultSet, secondResultSet);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(false);

        try (Stream<Dataset> stream = JdbcUtil.streamAllResultSets(mockStatement)) {
            assertTrue(stream.first().isPresent(), "the first ResultSet should be extracted");
        }

        verify(mockResultSet).close();
        verify(mockStatement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        verifyNoInteractions(secondResultSet);
        verify(mockStatement, never()).close();
    }

    // KEEP_CURRENT_RESULT rejected with SQLFeatureNotSupportedException although the driver's capability could not be
    // read (no connection): the iterator falls back to a deferred getMoreResults(), delivers every result set while it
    // is still open, never retries KEEP_CURRENT_RESULT, and stops at the end of the results.
    @Test
    public void testIterateAllResultSets_KeepCurrentResultNotSupported_DefersAdvance() throws SQLException {
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        when(mockStatement.getResultSet()).thenReturn(rs1, rs2);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(new java.sql.SQLFeatureNotSupportedException("KEEP_CURRENT_RESULT"));
        when(mockStatement.getMoreResults()).thenReturn(true, false);
        when(mockStatement.getUpdateCount()).thenReturn(-1);

        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);

        assertTrue(iter.hasNext());
        iter.next().next();
        verify(rs1).next();
        verify(mockStatement, never()).getMoreResults();
        verify(rs1, never()).close();

        assertTrue(iter.hasNext());
        verify(mockStatement).getMoreResults();
        iter.next().next();
        verify(rs2).next();

        assertFalse(iter.hasNext());
        assertThrows(NoSuchElementException.class, iter::next);
        verify(mockStatement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        verify(mockStatement, org.mockito.Mockito.times(2)).getMoreResults();
        iter.closeResource();
    }

    // Regression: a driver reporting supportsMultipleOpenResults() == false used to have EVERY getMoreResults(KEEP_CURRENT_RESULT)
    // failure reinterpreted as "unsupported", so a genuine failure (e.g. a timeout) was swallowed and iteration ended
    // normally. The capability is now checked up front: KEEP_CURRENT_RESULT is never called for such a driver, and a
    // failure of the deferred getMoreResults() propagates.
    @Test
    public void testIterateAllResultSets_DriverWithoutMultipleOpenResults_NeverCallsKeepCurrentResultAndPropagatesTimeout() throws SQLException {
        final java.sql.SQLTimeoutException timeout = new java.sql.SQLTimeoutException("query timed out");
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockConnection.getMetaData()).thenReturn(mockDatabaseMetaData);
        when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenReturn(false);
        when(mockStatement.getMoreResults()).thenThrow(timeout);

        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);

        iter.next().next();
        verify(mockResultSet).next();
        assertSame(timeout, assertThrows(UncheckedSQLException.class, iter::hasNext).getCause());
        verify(mockStatement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        iter.closeResource();
    }

    // A timeout from getMoreResults(KEEP_CURRENT_RESULT) on a driver that declares multiple-open-result support, or
    // whose capability is unknown, is a real failure: it propagates on the following demand. The delivered result
    // belongs to the caller, so the iterator must not close it on that failure.
    @Test
    public void testIterateAllResultSets_KeepCurrentResultTimeoutIsNeverTreatedAsUnsupported() throws SQLException {
        final java.sql.SQLTimeoutException timeout = new java.sql.SQLTimeoutException("query timed out");
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(timeout);

        // Capability unknown (no connection).
        when(mockStatement.getConnection()).thenReturn(null);
        final ObjIteratorEx<ResultSet> unknownCapability = JdbcUtil.iterateAllResultSets(mockStatement, true);
        unknownCapability.next();
        assertSame(timeout, assertThrows(UncheckedSQLException.class, unknownCapability::hasNext).getCause());
        unknownCapability.closeResource();

        // Capability declared.
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockConnection.getMetaData()).thenReturn(mockDatabaseMetaData);
        when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenReturn(true);
        final ObjIteratorEx<ResultSet> declaredCapability = JdbcUtil.iterateAllResultSets(mockStatement, true);
        declaredCapability.next();
        assertSame(timeout, assertThrows(UncheckedSQLException.class, declaredCapability::hasNext).getCause());
        declaredCapability.closeResource();

        verify(mockResultSet, never()).close();
        verify(mockStatement, never()).getMoreResults();
    }

    // Regression: streamAllResultSets(stmt) hardcoded isFirstResultSet=true. If the user called
    // stmt.execute(...) and the first result was an update count (so stmt.getResultSet() returns null),
    // the iterator broke out of its loop and the stream terminated empty even when more ResultSets
    // followed. The fix falls through to advance via getMoreResults/getUpdateCount in that case.
    @Test
    public void testIterateAllResultSets_FirstIsUpdateCountAdvancesToNextResultSet() throws Exception {
        final Statement stmt = mock(Statement.class);
        final ResultSet realRs = mock(ResultSet.class);

        // 1st hasNext: getResultSet() returns null (update count); fall through; getUpdateCount()
        // returns >=0 so getMoreResults() runs; 2nd iteration getResultSet() returns the real RS.
        when(stmt.getResultSet()).thenReturn(null).thenReturn(realRs);
        when(stmt.getUpdateCount()).thenReturn(1).thenReturn(-1);
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);

        final java.lang.reflect.Method m = JdbcUtil.class.getDeclaredMethod("iterateAllResultSets", Statement.class, boolean.class);
        m.setAccessible(true);

        @SuppressWarnings("unchecked")
        java.util.Iterator<ResultSet> it = (java.util.Iterator<ResultSet>) m.invoke(null, stmt, true);

        assertTrue(it.hasNext(), "iterator must surface the ResultSet that comes after the leading update count");
        final ResultSet surfaced = it.next();
        // Surfaced ResultSets are wrapped for parity with single-ResultSet reads (executeQuery).
        assertTrue(surfaced instanceof com.landawn.abacus.jdbc.ResultSetProxy);
        surfaced.next();
        verify(realRs).next(); // the proxy delegates to the underlying ResultSet
        assertFalse(it.hasNext(), "iterator must terminate when there are no more results");
    }

    @Test
    @Tag("2025")
    public void testIterateAllResultSets_AdvanceFailureLeavesDeliveredResultWithCaller() throws SQLException {
        // hasNext() pulls the first ResultSet into the holder via stmt.getResultSet().
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        // next() delivers the result without advancing. A failure on the next demand must not close the result
        // that the caller now owns, even if iterator cleanup follows the failure.
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(new SQLException("driver error during getMoreResults"));

        com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);
        try {
            assertTrue(iter.hasNext(), "first ResultSet should be available");
            final ResultSet delivered = iter.next();
            UncheckedSQLException ex = assertThrows(UncheckedSQLException.class, iter::hasNext);
            assertNotNull(ex.getCause());
            verify(mockResultSet, never()).close();
            delivered.close();
            verify(mockResultSet).close();
        } finally {
            iter.closeResource();
        }
    }

    // Closing the iterator right after a deferred-advance delivery leaves the delivered result set to the caller and
    // does not advance the statement.
    @Test
    public void testIterateAllResultSets_KeepCurrentResultNotSupported_CloseAfterDeliveryDoesNotAdvance() throws SQLException {
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(new java.sql.SQLFeatureNotSupportedException("KEEP_CURRENT_RESULT"));

        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);
        assertNotNull(iter.next());
        iter.closeResource();

        assertFalse(iter.hasNext());
        verify(mockStatement, never()).getMoreResults();
        verify(mockResultSet, never()).close();
    }

    // A driver that supports multiple open results reports a real failure on advancing after delivery.
    @Test
    public void testIterateAllResultSets_KeepCurrentResultFailureOnDriverSupportingMultipleOpenResults_Propagates() throws SQLException {
        final SQLException failure = new SQLException("deadlock");
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(failure);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenReturn(true);

        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);

        assertNotNull(iter.next());
        assertSame(failure, assertThrows(UncheckedSQLException.class, iter::hasNext).getCause());
        iter.closeResource();
        verify(mockResultSet, never()).close();
        verify(mockStatement, never()).getMoreResults();
    }

    // If the driver's capabilities cannot be read, KEEP_CURRENT_RESULT support is assumed, so its failure propagates
    // unchanged (the lookup failure is only logged).
    @Test
    public void testIterateAllResultSets_MetadataFailure_AssumesKeepCurrentResultAndPropagatesItsFailure() throws SQLException {
        final SQLException failure = new SQLException("getMoreResults failed");
        final SQLException metadataFailure = new SQLException("connection is closed");
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(failure);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockConnection.getMetaData()).thenThrow(metadataFailure);

        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(mockStatement, true);

        assertNotNull(iter.next());
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, iter::hasNext);
        assertSame(failure, thrown.getCause());
        assertEquals(0, failure.getSuppressed().length);
        iter.closeResource();
        verify(mockResultSet, never()).close();
        verify(mockStatement, never()).getMoreResults();
    }

    @Test
    public void testPageFactoriesValidateParametersInSignatureOrder() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.queryByPage((DataSource) null, null, 0, null)).getMessage().contains("ds"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.queryByPage((Connection) null, null, 0, null)).getMessage().contains("conn"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.queryByPage(mockDataSource, null, 0, null)).getMessage().contains("sql"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.queryByPage(mockConnection, "SELECT 1", 0, null)).getMessage()
                .contains("pageSize"));
        verifyNoInteractions(mockDataSource, mockConnection);
    }

    @Test
    public void testQueryByPage() throws SQLException {
        String query = "SELECT * FROM users WHERE id > ? ORDER BY id LIMIT 10";
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L);

        Stream<Dataset> pages = JdbcUtil.queryByPage(mockDataSource, query, 10, (pq, prev) -> {
            pq.setLong(1, 0);
        });

        Dataset firstPage = pages.first().orElse(null);
        assertNotNull(firstPage);
        // The mock returned one row, so the first page should contain exactly one row
        assertEquals(1, firstPage.size(), "first page should contain the single returned row");
    }

    // Regression: writeBlobToFile / writeClobToFile leaked the InputStream / Reader they obtained
    // from the Blob/Clob, because IOUtil.write closes only the output stream. The fix wraps the
    // input in try-with-resources.
    @Test
    public void testWriteBlobToFile_ClosesBinaryStream() throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.io.InputStream tracked = new java.io.ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        Blob blob = mock(Blob.class);
        when(blob.getBinaryStream()).thenReturn(tracked);

        File tmp = File.createTempFile("blob-leak-test", ".bin");
        tmp.deleteOnExit();
        try {
            JdbcUtil.writeBlobToFile(blob, tmp);
        } finally {
            tmp.delete();
        }

        assertTrue(closed.get(), "writeBlobToFile must close the InputStream returned by Blob.getBinaryStream()");
        verify(blob).free();
    }

    @Test
    public void testWriteClobToFile_ClosesCharacterStream() throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.io.Reader tracked = new java.io.StringReader("hello") {
            @Override
            public void close() {
                closed.set(true);
                super.close();
            }
        };
        Clob clob = mock(Clob.class);
        when(clob.getCharacterStream()).thenReturn(tracked);

        File tmp = File.createTempFile("clob-leak-test", ".txt");
        tmp.deleteOnExit();
        try {
            JdbcUtil.writeClobToFile(clob, tmp);
        } finally {
            tmp.delete();
        }

        assertTrue(closed.get(), "writeClobToFile must close the Reader returned by Clob.getCharacterStream()");
        verify(clob).free();
    }

    @Test
    public void testDefaultFetchSizeForStream() {
        assertEquals(100, JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM);
    }

    @Test
    public void testRowIteratorCountAndAdvanceRememberExhaustion() throws SQLException {
        for (int variant : new int[] { 0, 2 }) {
            for (boolean count : new boolean[] { true, false }) {
                final ResultSet rs = mock(ResultSet.class);
                when(rs.getMetaData()).thenReturn(mockResultSetMetaData);
                when(rs.next()).thenReturn(true, false).thenThrow(new SQLException("Cursor is already after the last row"));
                final ObjIteratorEx<Integer> iter = rowIterator(rs, variant);

                assertTrue(iter.hasNext());
                if (count) {
                    assertEquals(1, iter.count());
                } else {
                    iter.advance(2);
                }

                assertFalse(iter.hasNext());
                assertEquals(0, iter.count());
                assertThrows(NoSuchElementException.class, iter::next);
                verify(rs, org.mockito.Mockito.times(2)).next();
            }
        }
    }

    @Test
    public void testRowIteratorsRememberExhaustion() throws SQLException {
        for (int variant = 0; variant < 4; variant++) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(mockResultSetMetaData);
            when(rs.next()).thenReturn(true, false).thenThrow(new SQLException("Cursor is already after the last row"));
            final ObjIteratorEx<Integer> iter = rowIterator(rs, variant);

            assertEquals(1, iter.next());
            assertFalse(iter.hasNext());
            assertFalse(iter.hasNext());
            assertThrows(NoSuchElementException.class, iter::next);
            assertEquals(0, iter.count());
            iter.advance(1);
            assertFalse(iter.hasNext());
            verify(rs, org.mockito.Mockito.times(2)).next();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closingFromFilterStopsLookaheadWithoutMappingOrAdvancingAgain(final boolean accept) throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        final AtomicReference<Stream<Integer>> current = new AtomicReference<>();
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> {
            current.get().close();
            return accept;
        }, row -> row.getInt(1))) {
            current.set(rows);
            final java.util.Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }
        verify(mockResultSet).next();
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @Test
    void closingDuringLabelLookupPreventsMappingAPrefetchedRow() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, (row, labels) -> row.getInt(1))) {
            when(mockResultSet.getMetaData()).thenAnswer(invocation -> {
                rows.close();
                return null;
            });
            final java.util.Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertTrue(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
        }
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @Test
    void closeDuringFilterMetadataLookupLeavesNoPrefetchedRowOrLabels() throws ReflectiveOperationException, SQLException {
        when(mockResultSet.next()).thenReturn(true);
        final AtomicInteger filters = new AtomicInteger();
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, (row, labels) -> filters.incrementAndGet() == 1, (row, labels) -> row.getInt(1))) {
            when(mockResultSet.getMetaData()).thenAnswer(invocation -> {
                rows.close();
                return null;
            });
            final java.util.Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            final var labels = iterator.getClass().getDeclaredField("columnLabels");
            labels.setAccessible(true);
            assertNull(labels.get(iterator));
        }
        assertEquals(0, filters.get());
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @Test
    void closeInNextDoesNotInvokeTheFilterWithAReleasedResultSet() throws SQLException {
        final AtomicInteger filters = new AtomicInteger();
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> filters.incrementAndGet() == 1, row -> row.getInt(1))) {
            when(mockResultSet.next()).thenAnswer(invocation -> {
                rows.close();
                return true;
            }).thenReturn(false);
            assertFalse(Stream.iteratorWithoutCloseWarning(rows).hasNext());
        }
        assertEquals(0, filters.get());
        verify(mockResultSet).next();
        verify(mockResultSet, never()).close();
    }

    @Test
    void closeDuringAdvanceStopsSkippingTheBorrowedCursor() throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> row.getInt(1))) {
            when(mockResultSet.next()).thenAnswer(invocation -> {
                rows.close();
                return true;
            }).thenReturn(true, true, false);
            final ObjIteratorEx<Integer> iterator = (ObjIteratorEx<Integer>) Stream.iteratorWithoutCloseWarning(rows);
            iterator.advance(3);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }
        verify(mockResultSet).next();
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "getRow", "type", "absolute", "failedAbsolute", "last", "lastRow", "failedPosition", "beforeFirst", "forward", "manual",
            "overshoot" })
    void cancelledAdvanceDoesNotMoveTheCursorAfterTheClosingCallback(final String stage) throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> row.getInt(1))) {
            switch (stage) {
                case "getRow" -> when(mockResultSet.getRow()).thenAnswer(invocation -> {
                    rows.close();
                    return 0;
                });
                case "type" -> when(mockResultSet.getType()).thenAnswer(invocation -> {
                    rows.close();
                    return ResultSet.TYPE_SCROLL_INSENSITIVE;
                });
                case "absolute", "failedAbsolute" -> when(mockResultSet.absolute(3)).thenAnswer(invocation -> {
                    rows.close();
                    if (stage.equals("failedAbsolute")) {
                        throw new SQLException("scroll failed");
                    }
                    return false;
                });
                case "last" -> when(mockResultSet.last()).thenAnswer(invocation -> {
                    rows.close();
                    return true;
                });
                case "lastRow" -> {
                    when(mockResultSet.last()).thenReturn(true);
                    when(mockResultSet.getRow()).thenReturn(0, 0).thenAnswer(invocation -> {
                        rows.close();
                        return 1;
                    });
                }
                case "failedPosition" -> {
                    when(mockResultSet.absolute(3)).thenThrow(new SQLFeatureNotSupportedException());
                    when(mockResultSet.getRow()).thenReturn(0).thenAnswer(invocation -> {
                        rows.close();
                        return 4;
                    });
                }
                case "beforeFirst" -> {
                    when(mockResultSet.absolute(4)).thenThrow(new SQLFeatureNotSupportedException());
                    when(mockResultSet.getRow()).thenReturn(1, 0);
                    when(mockResultSet.isBeforeFirst()).thenAnswer(invocation -> {
                        rows.close();
                        return true;
                    });
                }
                case "forward" -> when(mockResultSet.getRow()).thenThrow(new SQLException("no position"));
                case "manual" -> when(mockResultSet.absolute(3)).thenThrow(new SQLException("unsupported"));
                case "overshoot" -> {
                    when(mockResultSet.absolute(3)).thenThrow(new SQLException("overshot"));
                    when(mockResultSet.getRow()).thenReturn(0, 4);
                }
                default -> throw new AssertionError(stage);
            }
            when(mockResultSet.next()).thenAnswer(invocation -> {
                rows.close();
                return true;
            }).thenThrow(new AssertionError("advanced again after close"));
            final ObjIteratorEx<Integer> iterator = (ObjIteratorEx<Integer>) Stream.iteratorWithoutCloseWarning(rows);
            iterator.advance(3);
            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
        }

        if (stage.equals("getRow")) {
            verify(mockResultSet, never()).isAfterLast();
            verify(mockResultSet, never()).getType();
        }
        if (stage.equals("type") || stage.equals("getRow")) {
            verify(mockResultSet, never()).absolute(3);
        }
        if (stage.equals("last")) {
            verify(mockResultSet, org.mockito.Mockito.times(2)).getRow();
        }
        if (stage.equals("lastRow")) {
            verify(mockResultSet, org.mockito.Mockito.times(3)).getRow();
        }
        if (stage.equals("beforeFirst")) {
            verify(mockResultSet).isBeforeFirst();
        }
        if (stage.equals("absolute") || stage.equals("failedAbsolute")) {
            verify(mockResultSet).getRow();
        }
        if (stage.equals("forward") || stage.equals("manual") || stage.equals("overshoot")) {
            verify(mockResultSet).next();
        } else {
            verify(mockResultSet, never()).next();
        }
        if (!stage.equals("overshoot")) {
            verify(mockResultSet, never()).beforeFirst();
        }
        verify(mockResultSet, never()).unwrap(ResultSet.class);
        verify(mockResultSet, never()).afterLast();
        verify(mockResultSet, never()).close();
    }

    @Test
    void closeFromGetTypeSkipsEvenAPreviouslyEnabledDriverProbe() throws SQLException {
        // A previous driver's rejection enables the per-driver support check on subsequent skips.
        final ResultSet previous = mock(ResultSet.class);
        when(previous.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(previous.absolute(2)).thenThrow(new SQLFeatureNotSupportedException());
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> row.getInt(1))) {
            JdbcUtil.skip(previous, 2);
            assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(previous.getClass()));
            when(mockResultSet.getType()).thenAnswer(invocation -> {
                rows.close();
                return ResultSet.TYPE_SCROLL_INSENSITIVE;
            });

            final ObjIteratorEx<Integer> iterator = (ObjIteratorEx<Integer>) Stream.iteratorWithoutCloseWarning(rows);
            iterator.advance(3);
            assertFalse(iterator.hasNext());
            verify(mockResultSet, never()).unwrap(ResultSet.class);
            verify(mockResultSet, never()).next();
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closingDuringColumnReadReleasesTheUndeliveredHandle(final boolean named) throws SQLException {
        final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
        final SQLException cleanup = new SQLException("free");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.findColumn("item")).thenReturn(1);
        doThrow(cleanup).when(handle).free();
        try (Stream<Object> rows = named ? JdbcUtil.stream(mockResultSet, "item") : JdbcUtil.stream(mockResultSet, 1)) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                rows.close();
                return handle;
            });

            final var iterator = Stream.iteratorWithoutCloseWarning(rows);
            final NoSuchElementException failure = assertThrows(NoSuchElementException.class, iterator::next);
            assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
            assertFalse(iterator.hasNext());
        }
        verify(handle).free();
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "array", "list", "map", "default", "filtered", "custom" })
    void deferredQueryCloseFailureReleasesOnlyBuiltInRows(final String mode) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final IllegalStateException failure = new IllegalStateException("query close");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        final PreparedQuery query = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });

        try (Stream<?> rows = switch (mode) {
            case "scalar" -> query.stream(Object.class);
            case "array" -> query.stream(Object[].class);
            case "list" -> query.stream(List.class);
            case "map" -> query.stream(java.util.Map.class);
            case "default" -> query.stream();
            case "filtered" -> query.stream((rs, labels) -> true, Jdbc.BiRowMapper.TO_ARRAY);
            case "custom" -> query.stream((RowMapper<Object>) rs -> rs.getObject(1));
            default -> throw new AssertionError(mode);
        }) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                // The query can only run its close handler once this getter has returned.
                rows.close();
                return handle;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
        }
        verify(mockResultSet).getObject(1);
        verify(mockResultSet).close();
        verify(handle, org.mockito.Mockito.times("custom".equals(mode) ? 0 : 1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "row", "rows", "biRows" })
    void deferredCleanupDoesNotWalkTheContentsOfASingleColumn(final String mode) throws SQLException {
        final java.sql.Array nested = mock(java.sql.Array.class);
        final IllegalStateException failure = new IllegalStateException("query close");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockPreparedStatement.execute()).thenReturn(true);
        when(mockPreparedStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockPreparedStatement.getUpdateCount()).thenReturn(-1);
        final PreparedQuery query = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });
        try (Stream<?> rows = switch (mode) {
            case "scalar" -> query.stream(Object.class);
            case "row" -> query.stream(List.class);
            case "rows" -> query.streamAllResultSets(Jdbc.ResultExtractor.toList(Object.class));
            case "biRows" -> query.streamAllResultSets(Jdbc.BiResultExtractor.toList(Object.class));
            default -> throw new AssertionError(mode);
        }) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                rows.close();
                return List.of(nested);
            });
            assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
        }
        verify(mockResultSet).close();
        verify(nested, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findColumn", "fallback", "statement", "index", "object", "labels" })
    void closingDuringColumnResolutionDiscardsTheValue(final String stage) throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        try (Stream<Integer> rows = stage.equals("index") ? JdbcUtil.stream(mockResultSet, 1) : JdbcUtil.stream(mockResultSet, "id")) {
            when(mockResultSet.findColumn("id")).thenAnswer(invocation -> {
                if (stage.equals("findColumn") || stage.equals("fallback")) {
                    rows.close();
                }
                return stage.equals("fallback") || stage.equals("labels") ? 0 : 1;
            });
            when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
            when(mockResultSetMetaData.getColumnLabel(1)).thenAnswer(invocation -> {
                rows.close();
                return "other";
            });
            when(mockResultSet.getStatement()).thenAnswer(invocation -> {
                if (!stage.equals("object")) {
                    rows.close();
                }
                return null;
            });
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                rows.close();
                return 42;
            });
            final java.util.Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            if (stage.equals("findColumn") || stage.equals("fallback")) {
                verify(mockResultSet, never()).getStatement();
                verify(mockResultSet, never()).getMetaData();
            }
            if (stage.equals("labels")) {
                verify(mockResultSetMetaData, never()).getColumnLabel(2);
                verify(mockResultSetMetaData, never()).getColumnName(1);
            }
        }
        verify(mockResultSet).next();
        verify(mockResultSet, org.mockito.Mockito.times(stage.equals("object") ? 1 : 0)).getObject(1);
        verify(mockResultSet, never()).close();
    }

    @Test
    void closeDuringCountStopsReadingTheBorrowedCursor() throws SQLException {
        try (Stream<Integer> rows = JdbcUtil.stream(mockResultSet, row -> row.getInt(1))) {
            when(mockResultSet.next()).thenAnswer(invocation -> {
                rows.close();
                return true;
            }).thenReturn(false);
            assertEquals(0L, rows.count());
        }
        verify(mockResultSet).next();
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    void closingRowStreamDiscardsLookaheadWithoutClosingTheBorrowedCursor(final int variant) throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        final Stream<Integer> rows = switch (variant) {
            case 0 -> JdbcUtil.stream(mockResultSet, row -> row.getInt(1));
            case 1 -> JdbcUtil.stream(mockResultSet, row -> true, row -> row.getInt(1));
            case 2 -> JdbcUtil.stream(mockResultSet, (row, labels) -> row.getInt(1));
            default -> JdbcUtil.stream(mockResultSet, (row, labels) -> true, (row, labels) -> row.getInt(1));
        };
        final java.util.Iterator<Integer> iterator;
        try (rows) {
            iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertTrue(iterator.hasNext());
        }

        assertFalse(iterator.hasNext());
        assertThrows(NoSuchElementException.class, iterator::next);
        verify(mockResultSet).next();
        verify(mockResultSet, never()).getInt(1);
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void rowIteratorCloseCallbackRunsOnceWithoutClosingBorrowedResultSet(final int variant) throws SQLException {
        final AtomicInteger closes = new AtomicInteger();
        final ObjIteratorEx<Integer> iterator = closeableRowIterator(variant, closes::incrementAndGet);

        iterator.closeResource();
        iterator.closeResource();

        assertEquals(1, closes.get());
        verify(mockResultSet, never()).close();
        verify(mockResultSet, never()).next();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void rowIteratorCloseWithoutCallbackKeepsBorrowedResultSet(final int variant) throws SQLException {
        final ObjIteratorEx<Integer> iterator = closeableRowIterator(variant, null);

        assertDoesNotThrow(iterator::closeResource);
        assertDoesNotThrow(iterator::closeResource);

        verify(mockResultSet, never()).close();
        verify(mockResultSet, never()).next();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void failedRowIteratorCloseCallbackIsNotRetried(final int variant) throws SQLException {
        final AtomicInteger closes = new AtomicInteger();
        final IllegalStateException failure = new IllegalStateException("close failed");
        final ObjIteratorEx<Integer> iterator = closeableRowIterator(variant, () -> {
            closes.incrementAndGet();
            throw failure;
        });

        assertSame(failure, assertThrows(IllegalStateException.class, iterator::closeResource));
        assertDoesNotThrow(iterator::closeResource);

        assertEquals(1, closes.get());
        assertFalse(iterator.hasNext());
        assertEquals(0, iterator.count());
        iterator.advance(1);
        verify(mockResultSet, never()).next();
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    void rowIteratorPreservesMappingSqlException(final int variant) throws SQLException {
        final SQLException failure = new SQLException("mapping failed");
        when(mockResultSet.next()).thenReturn(true);
        final ObjIteratorEx<Integer> iterator = switch (variant) {
            case 0 -> JdbcUtil.iterate(mockResultSet, (RowMapper<Integer>) row -> {
                throw failure;
            }, null);
            case 1 -> JdbcUtil.iterate(mockResultSet, row -> true, (RowMapper<Integer>) row -> {
                throw failure;
            }, null);
            case 2 -> JdbcUtil.iterate(mockResultSet, (BiRowMapper<Integer>) (row, labels) -> {
                throw failure;
            }, null);
            default -> JdbcUtil.iterate(mockResultSet, (row, labels) -> true, (BiRowMapper<Integer>) (row, labels) -> {
                throw failure;
            });
        };

        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::next).getCause());
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2 })
    void rowIteratorCountAndAdvancePreserveCursorFailure(final int variant) throws SQLException {
        final SQLException failure = new SQLException("cursor failed");
        when(mockResultSet.next()).thenThrow(failure);
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> rowIterator(mockResultSet, variant).count()).getCause());
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> rowIterator(mockResultSet, variant).advance(1)).getCause());
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2 })
    void failedAdvanceDoesNotExposeTheLastSkippedRow(final int variant) throws SQLException {
        final SQLException failure = new SQLException("fetch failed");
        // One row has been prefetched. Skipping the next two moves once and then fails.
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(mockResultSet.next()).thenReturn(true, true).thenThrow(failure).thenReturn(true, false);
        final ObjIteratorEx<Integer> iterator = rowIterator(mockResultSet, variant);

        assertTrue(iterator.hasNext());
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> iterator.advance(3)).getCause());
        assertEquals(1, iterator.next());
        assertFalse(iterator.hasNext(), "The row after the failure was the last row");
        verify(mockResultSet, org.mockito.Mockito.times(5)).next();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    void nonPositiveAdvancesLeaveTheCursorUntouched(final int variant) throws SQLException {
        final ObjIteratorEx<Integer> iterator = rowIterator(mockResultSet, variant);
        iterator.advance(-1);
        iterator.advance(0);

        verify(mockResultSet, never()).next();
        verify(mockResultSet, never()).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void successfulAdvanceSkipsExactlyTheRequestedRowsEvenWithLookahead(final boolean lookahead) throws SQLException {
        final AtomicInteger rowNumber = new AtomicInteger();
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(mockResultSet.next()).thenAnswer(call -> rowNumber.incrementAndGet() <= 4);
        final ObjIteratorEx<Integer> iterator = JdbcUtil.iterate(mockResultSet, (RowMapper<Integer>) row -> rowNumber.get(), null);

        if (lookahead) {
            assertTrue(iterator.hasNext());
        }
        iterator.advance(3);
        assertEquals(4, iterator.next());
        assertFalse(iterator.hasNext());
        assertEquals(5, rowNumber.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void filteredIteratorsAdvanceAndCountOnlyMatchingRows(final boolean withLabels) throws SQLException {
        final AtomicInteger rowNumber = new AtomicInteger();
        final AtomicInteger mapped = new AtomicInteger();
        when(mockResultSet.next()).thenAnswer(call -> rowNumber.incrementAndGet() <= 6);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        final RowMapper<Integer> mapper = row -> {
            mapped.incrementAndGet();
            return rowNumber.get();
        };
        final ObjIteratorEx<Integer> iterator = withLabels
                ? JdbcUtil.iterate(mockResultSet, (row, labels) -> rowNumber.get() % 2 == 0, (row, labels) -> mapper.apply(row))
                : JdbcUtil.iterate(mockResultSet, row -> rowNumber.get() % 2 == 0, mapper, null);

        assertTrue(iterator.hasNext());
        iterator.advance(1);
        assertEquals(4, iterator.next());
        assertEquals(1, iterator.count());
        assertEquals(3, mapped.get(), "Custom callbacks still run for every match");
        assertFalse(iterator.hasNext());
        assertEquals(7, rowNumber.get());
        verify(mockResultSet, org.mockito.Mockito.times(withLabels ? 1 : 0)).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void filteredBuiltInReadersFetchOnlyDeliveredHandles(final boolean withLabels) throws SQLException {
        final AtomicInteger position = new AtomicInteger();
        final Blob blob = mock(Blob.class);
        when(mockResultSet.next()).thenAnswer(call -> position.incrementAndGet() <= 6);
        when(mockResultSet.getBlob(1)).thenReturn(blob);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        final RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;
        final ObjIteratorEx<Blob> rows = withLabels ? JdbcUtil.iterate(mockResultSet, (row, labels) -> position.get() % 2 == 0, mapper.toBiRowMapper())
                : JdbcUtil.iterate(mockResultSet, row -> position.get() % 2 == 0, mapper, null);

        assertTrue(rows.hasNext());
        rows.advance(1);
        assertSame(blob, rows.next());
        assertEquals(4, position.get());
        assertEquals(1, rows.count());
        verify(mockResultSet).getBlob(1);
        verify(blob, never()).free();
    }

    public record Payload(Blob payload) {
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void filteredCountsAndAdvancesSkipBeanAndDisposableReaders(final boolean bean) throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(mockResultSet.getBoolean(2)).thenReturn(true, false, true);
        final ObjIteratorEx<?> rows = bean
                ? JdbcUtil.iterate(mockResultSet, (rs, labels) -> rs.getBoolean(2),
                        BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).to(Payload.class))
                : JdbcUtil.iterate(mockResultSet, rs -> rs.getBoolean(2), RowMapper.toDisposableObjArray(), null);

        assertTrue(rows.hasNext());
        rows.advance(1);
        assertEquals(1, rows.count());
        verify(mockResultSet, never()).getObject(1);
        verify(mockResultSet, never()).getBlob(1);
    }

    @ParameterizedTest
    @ValueSource(strings = { "adapted", "builder" })
    void filteredRowReadersFetchOnlyDeliveredHandles(final String reader) throws SQLException {
        final Blob blob = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true, true, true, false);
        when(mockResultSet.getBlob(1)).thenReturn(blob);
        when(mockResultSet.getObject(1)).thenReturn(blob);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        final boolean adapted = reader.equals("adapted");
        final RowMapper<Object[]> mapper = adapted ? BiRowMapper.TO_ARRAY.toRowMapper() : RowMapper.builder().get(1, (row, i) -> row.getBlob(i)).toArray();
        final ObjIteratorEx<Object[]> rows = JdbcUtil.iterate(mockResultSet, row -> true, mapper, null);

        rows.advance(2);
        verify(mockResultSet, never()).getBlob(1);
        verify(mockResultSet, never()).getObject(1);
        final Object delivered = rows.next()[0];
        assertEquals(1, rows.count());

        // Only the delivered row was read. TO_ARRAY converts its Blob, while the custom getter lends it.
        if (adapted) {
            verify(mockResultSet).getObject(1);
        } else {
            assertSame(blob, delivered);
            verify(mockResultSet).getBlob(1);
            verify(blob, never()).free();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void pageFailureSurvivesARepeatedCloseFailureEvenWithAutoCloseDisabled(final boolean autoClose) throws SQLException {
        final IllegalStateException failure = new IllegalStateException("page");
        try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(mockDataSource, "select 1", 10, (query, previous) -> {
            query.closeAfterExecution(autoClose);
            query.onClose(() -> {
                throw failure;
            });
        }, (Jdbc.ResultExtractor<List<Integer>>) rows -> {
            throw failure;
        })) {
            assertSame(failure, assertThrows(IllegalStateException.class, pages::toList));
            assertEquals(0, failure.getSuppressed().length);
        }
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void pageCleanupPreservesSuppressedInterruptWithAutoCloseDisabled() throws SQLException {
        final SQLException failure = new SQLException("page");
        final InterruptedException interrupted = new InterruptedException("page close");
        when(mockPreparedStatement.executeQuery()).thenThrow(failure);

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "select 1", 10, (query, previous) -> {
            query.closeAfterExecution(false);
            query.onClose(() -> {
                throw JdbcFailures.rethrow(interrupted);
            });
        })) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, pages::toList).getCause());
            assertSame(interrupted, failure.getSuppressed()[0]);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void pagingOwnsTheQueryEvenWhenTheSetterDisablesAutoClose(final boolean fail) throws SQLException {
        final SQLException failure = new SQLException("page failed");
        if (fail) {
            when(mockPreparedStatement.executeQuery()).thenThrow(failure);
        }

        try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(mockDataSource, "select :id", 10, (query, previous) -> {
            query.closeAfterExecution(false);
            query.setInt(1, 12);
        }, rows -> List.<Integer> of())) {
            if (fail) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, pages::toList).getCause());
            } else {
                assertTrue(pages.toList().isEmpty());
                verify(mockResultSet).close();
            }
        }

        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @ParameterizedTest(name = "dataSource={0}, named={1}, extractor={2}")
    @CsvSource({ "false, false, 0", "false, false, 1", "false, false, 2", "false, true, 0", "false, true, 1", "false, true, 2", "true, false, 0",
            "true, false, 1", "true, false, 2", "true, true, 0", "true, true, 1", "true, true, 2" })
    @SuppressWarnings("rawtypes")
    void pageExecutionFailurePreservesCauseAndConnectionOwnership(final boolean fromDataSource, final boolean named, final int extractorKind)
            throws SQLException {
        final SQLException failure = new SQLException("page query failed");
        when(mockPreparedStatement.executeQuery()).thenThrow(failure);
        final String sql = named ? "select :value" : "select ?";
        final Jdbc.BiParametersSetter<AbstractQuery, Dataset> setter = (query, previous) -> query.setInt(1, 42);
        final Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.TO_DATASET;
        final Jdbc.BiResultExtractor<Dataset> biExtractor = (rows, labels) -> extractor.apply(rows);

        try (Stream<Dataset> pages = fromDataSource ? switch (extractorKind) {
            case 0 -> JdbcUtil.queryByPage(mockDataSource, sql, 10, setter);
            case 1 -> JdbcUtil.queryByPage(mockDataSource, sql, 10, setter, extractor);
            default -> JdbcUtil.queryByPage(mockDataSource, sql, 10, setter, biExtractor);
        } : switch (extractorKind) {
            case 0 -> JdbcUtil.queryByPage(mockConnection, sql, 10, setter);
            case 1 -> JdbcUtil.queryByPage(mockConnection, sql, 10, setter, extractor);
            default -> JdbcUtil.queryByPage(mockConnection, sql, 10, setter, biExtractor);
        }) {
            verify(mockPreparedStatement, never()).executeQuery();
            assertSame(failure, assertThrows(UncheckedSQLException.class, pages::toList).getCause());
        }

        verify(mockPreparedStatement).setInt(1, 42);
        verify(mockPreparedStatement).close();
        if (fromDataSource) {
            verify(mockConnection).close();
        } else {
            verify(mockConnection, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void biRowIteratorPreservesMetadataFailure(final boolean filtered) throws SQLException {
        final SQLException failure = new SQLException("column labels unavailable");
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getMetaData()).thenThrow(failure);
        final ObjIteratorEx<Integer> iterator = rowIterator(mockResultSet, filtered ? 3 : 2);

        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::next).getCause());
        verify(mockResultSet, never()).close();
    }

    @Test
    void streamRejectsAnUnknownColumnLabel() throws SQLException {
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        try (Stream<Object> values = JdbcUtil.stream(mockResultSet, "missing")) {
            assertTrue(assertThrows(IllegalArgumentException.class, values::toList).getMessage().contains("missing"));
        }
        verify(mockResultSet, never()).close();
    }

    @Test
    void iteratorCloseToleratesFailureToCloseAnUndeliveredResultSet() throws SQLException {
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        doThrow(new SQLException("close failed")).when(mockResultSet).close();
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(mockStatement, true);

        assertTrue(iterator.hasNext());
        assertDoesNotThrow(iterator::closeResource);
        assertDoesNotThrow(iterator::closeResource);
        verify(mockResultSet).close();
        verify(mockStatement, never()).close();
    }

    @Test
    void nextResultSetUnwrapsTheDriverFailure() throws SQLException {
        final SQLException failure = new SQLException("advancing results failed");
        when(mockStatement.getResultSet()).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.nextResultSet(JdbcUtil.iterateAllResultSets(mockStatement, true))));
    }

    @Test
    void unwrappingAnIteratorFailureRestoresTheInterruptionSuppressedDuringClose() {
        final SQLException read = new SQLException("read");
        final UncheckedSQLException wrapper = new UncheckedSQLException(read);
        final InterruptedException interrupted = new InterruptedException("close");
        wrapper.addSuppressed(interrupted);
        @SuppressWarnings("unchecked")
        final ObjIteratorEx<ResultSet> iterator = mock(ObjIteratorEx.class);
        when(iterator.hasNext()).thenThrow(wrapper);

        try {
            assertSame(read, assertThrows(SQLException.class, () -> JdbcUtil.hasNextResultSet(iterator)));
            assertEquals(List.of(interrupted), List.of(read.getSuppressed()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void resultSetAdaptersRetainOnlyAdditionalSuppressedFailuresWhenUnwrapping() {
        final SQLException read = new SQLException("read");
        final SQLException prior = new SQLException("already recorded");
        final SQLException close = new SQLException("close");
        read.addSuppressed(prior);
        final UncheckedSQLException wrapper = new UncheckedSQLException(read);
        wrapper.addSuppressed(close);
        wrapper.addSuppressed(read);
        @SuppressWarnings("unchecked")
        final ObjIteratorEx<ResultSet> iterator = mock(ObjIteratorEx.class);
        when(iterator.hasNext()).thenThrow(wrapper);
        when(iterator.next()).thenThrow(wrapper);

        assertSame(read, assertThrows(SQLException.class, () -> JdbcUtil.hasNextResultSet(iterator)));
        assertEquals(List.of(prior, close), List.of(read.getSuppressed()));
        assertSame(read, assertThrows(SQLException.class, () -> JdbcUtil.nextResultSet(iterator)));
        assertEquals(List.of(prior, close), List.of(read.getSuppressed()));
    }

    private ObjIteratorEx<Integer> closeableRowIterator(final int variant, final Runnable onClose) {
        return switch (variant) {
            case 0 -> JdbcUtil.iterate(mockResultSet, (RowMapper<Integer>) row -> 1, onClose);
            case 1 -> JdbcUtil.iterate(mockResultSet, row -> true, row -> 1, onClose);
            case 2 -> JdbcUtil.iterate(mockResultSet, (BiRowMapper<Integer>) (row, labels) -> 1, onClose);
            default -> throw new AssertionError(variant);
        };
    }

    private static ObjIteratorEx<Integer> rowIterator(final ResultSet rs, final int variant) {
        return switch (variant) {
            case 0 -> JdbcUtil.iterate(rs, (RowMapper<Integer>) row -> 1, null);
            case 1 -> JdbcUtil.iterate(rs, row -> true, row -> 1, null);
            case 2 -> JdbcUtil.iterate(rs, (BiRowMapper<Integer>) (row, labels) -> 1, null);
            default -> JdbcUtil.iterate(rs, (row, labels) -> true, (row, labels) -> 1);
        };
    }
}
