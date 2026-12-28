package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.query.ParsedSql;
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
    @ValueSource(booleans = { false, true })
    void datasetCancellationCannotMaskADeferredCursorError(final boolean labels) throws SQLException {
        final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
        final SQLException drain = new SQLException("drain");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        final ResultSet cursor = ResultSetProxy.wrap(mockResultSet, false, () -> {
            mockResultSet.close();
            throw drain;
        });
        try (Stream<Dataset> results = labels ? AbstractQuery.extractResults(Stream.of(cursor), Jdbc.BiResultExtractor.TO_DATASET)
                : AbstractQuery.extractResults(Stream.of(cursor), Jdbc.ResultExtractor.TO_DATASET)) {
            when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                results.close();
                return handle;
            });
            assertSame(drain, assertThrows(UncheckedSQLException.class, results::toList).getCause());
        }
        verify(handle).free();
        verify(mockResultSet).close();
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
    @ValueSource(ints = { 0, 1, 2, 3 })
    void closedRowIteratorEndsAndKeepsBorrowedResultSet(final int variant) throws SQLException {
        final ObjIteratorEx<Integer> iterator = rowIterator(mockResultSet, variant);

        assertDoesNotThrow(iterator::closeResource);
        assertDoesNotThrow(iterator::closeResource);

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
            });
            case 1 -> JdbcUtil.iterate(mockResultSet, row -> true, (RowMapper<Integer>) row -> {
                throw failure;
            });
            case 2 -> JdbcUtil.iterate(mockResultSet, (BiRowMapper<Integer>) (row, labels) -> {
                throw failure;
            });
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
        final ObjIteratorEx<Integer> iterator = JdbcUtil.iterate(mockResultSet, (RowMapper<Integer>) row -> rowNumber.get());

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
                : JdbcUtil.iterate(mockResultSet, row -> rowNumber.get() % 2 == 0, mapper);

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
                : JdbcUtil.iterate(mockResultSet, row -> position.get() % 2 == 0, mapper);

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
                : JdbcUtil.iterate(mockResultSet, rs -> rs.getBoolean(2), RowMapper.toDisposableObjArray());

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
        final ObjIteratorEx<Object[]> rows = JdbcUtil.iterate(mockResultSet, row -> true, mapper);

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

    // A page of one "tags" column holding the given JDBC arrays, one per row.
    private ResultSet arrayPage(final java.sql.Array... handles) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        when(rows.getMetaData()).thenReturn(mockResultSetMetaData);
        var next = when(rows.next());
        for (int i = 0; i < handles.length; i++) {
            next = next.thenReturn(true);
        }
        next.thenReturn(false);
        if (handles.length > 0) {
            when(rows.getObject(1)).thenReturn(handles[0], (Object[]) Arrays.copyOfRange(handles, 1, handles.length));
        }
        return rows;
    }

    private void stubArrayPages(final ResultSet... pages) throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("tags");
        when(mockPreparedStatement.executeQuery()).thenReturn(pages[0], Arrays.copyOfRange(pages, 1, pages.length));
    }

    @Test
    void queryByPage_directCount_releasesHandlesOfCountedPages() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final java.sql.Array third = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(first), arrayPage(second, third), arrayPage());
        final List<Integer> previousSizes = new ArrayList<>();

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents", 10,
                (query, previous) -> previousSizes.add(previous == null ? -1 : previous.size()))) {
            // The caller never receives a counted page, so it cannot free the handles in it.
            assertEquals(2, pages.count());
        }

        // Each counted page still reaches the setter of the next query.
        assertEquals(List.of(-1, 1, 2), previousSizes);
        verify(first).free();
        verify(second).free();
        verify(third).free();
    }

    @Test
    void queryByPage_step_releasesSteppedOverPagesAndLeavesDeliveredOnesToTheCaller() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array steppedOver = mock(java.sql.Array.class);
        final java.sql.Array third = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(first), arrayPage(steppedOver), arrayPage(third), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents", 10, (query, previous) -> {
        })) {
            // step(2) advances the stream past every second page without delivering it.
            final List<Dataset> delivered = pages.step(2).toList();

            assertEquals(2, delivered.size());
            assertSame(first, delivered.get(0).get(0, 0));
            assertSame(third, delivered.get(1).get(0, 0));
        }

        verify(steppedOver).free();
        verify(first, never()).free();
        verify(third, never()).free();
    }

    @Test
    void queryByPage_countedHandleReturnedAgainByALaterPage_isFreedOnce() throws SQLException {
        final java.sql.Array echoed = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(echoed), arrayPage(echoed), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents", 10, (query, previous) -> {
        })) {
            assertEquals(2, pages.count());
        }

        verify(echoed, times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "closeAfterHasNext" })
    void queryByPage_boundHandleReturnedInUndeliveredPage_staysWithTheCaller(final String mode) throws SQLException {
        final java.sql.Array bound = mock(java.sql.Array.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(bound, owned), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents WHERE tags = ?", 10,
                (query, previous) -> query.setArray(1, bound))) {
            if ("count".equals(mode)) {
                assertEquals(1, pages.count());
            } else {
                assertTrue(Stream.iteratorWithoutCloseWarning(pages).hasNext());
            }
        }

        // The driver returned the array that the setter had bound. Only the other one belongs to the stream.
        verify(owned, times(1)).free();
        verify(bound, never()).free();
    }

    @Test
    void queryByPage_failedReleaseOfCountedPage_endsTheStream() throws SQLException {
        final java.sql.Array broken = mock(java.sql.Array.class);
        final java.sql.Array sibling = mock(java.sql.Array.class);
        final java.sql.Array next = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("free failed");
        doThrow(failure).when(broken).free();
        stubArrayPages(arrayPage(broken, sibling), arrayPage(next), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents", 10, (query, previous) -> {
        })) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, pages::count).getCause());
        }

        // The first page is released once the second one has been read, which nobody receives either.
        verify(mockPreparedStatement, times(2)).executeQuery();
        verify(broken, times(1)).free();
        verify(sibling, times(1)).free();
        verify(next, times(1)).free();
    }

    // Keyset paging by an ARRAY column: the setter of the next query binds a handle of the page that was passed over.
    @ParameterizedTest
    @CsvSource({ "count, 4", "step, 2", "skip, 3", "toList, 4" })
    void queryByPage_jdbcHandleAsCursor_isUsableForTheNextPageOfEveryTraversal(final String traversal, final int expected) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:")) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE documents (tags INT ARRAY)");
            JdbcUtil.executeUpdate(connection, "INSERT INTO documents VALUES (ARRAY[1]), (ARRAY[2]), (ARRAY[3]), (ARRAY[4])");

            try (Stream<Dataset> pages = JdbcUtil.queryByPage(connection, "SELECT tags FROM documents WHERE tags > ? ORDER BY tags LIMIT 1", 1,
                    (query, previous) -> query.setArray(1,
                            previous == null ? connection.createArrayOf("INTEGER", new Object[] { 0 }) : previous.<java.sql.Array> get(0, 0)))) {
                assertEquals(expected, switch (traversal) {
                    case "count" -> pages.count();
                    case "step" -> pages.step(2).toList().size();
                    case "skip" -> pages.skip(1).toList().size();
                    default -> pages.toList().size();
                });
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "nextRead", "failedQuery", "closedBySetter", "closedByCaller" })
    void queryByPage_handlesOfASkippedPage_areFreedOnceWhenTheNextQueryIsDone(final String ending) throws SQLException {
        final java.sql.Array skipped = mock(java.sql.Array.class);
        final ResultSet first = arrayPage(skipped);
        final ResultSet last = arrayPage();
        final SQLException failure = new SQLException("second query failed");
        stubArrayPages(first, last);
        final AtomicInteger executions = new AtomicInteger();
        doAnswer(call -> {
            if (executions.incrementAndGet() == 1) {
                return first;
            }
            // The driver can read a bound handle as late as this.
            verify(skipped, never()).free();
            if ("failedQuery".equals(ending)) {
                throw failure;
            }
            return last;
        }).when(mockPreparedStatement).executeQuery();
        final AtomicReference<Stream<Dataset>> opened = new AtomicReference<>();

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents WHERE tags > ?", 10, (query, previous) -> {
            if (previous != null) {
                if ("closedBySetter".equals(ending)) {
                    opened.get().close();
                }
                verify(skipped, never()).free();
                query.setArray(1, previous.<java.sql.Array> get(0, 0));
            }
        })) {
            opened.set(pages);
            final ObjIteratorEx<Dataset> iterator = (ObjIteratorEx<Dataset>) Stream.iteratorWithoutCloseWarning(pages);
            iterator.advance(1);
            verify(skipped, never()).free();

            if ("failedQuery".equals(ending)) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
            } else if (!"closedByCaller".equals(ending)) {
                assertFalse(iterator.hasNext());
            }
        }

        verify(skipped, times(1)).free();
        assertEquals("nextRead".equals(ending) || "failedQuery".equals(ending) ? 2 : 1, executions.get());
    }

    // A handle bound to the first query only, which the driver returns in both pages, stays the caller's.
    @Test
    void queryByPage_handleOfTheCallerInSeveralSkippedPages_isNeverFreed() throws SQLException {
        final java.sql.Array input = mock(java.sql.Array.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(input), arrayPage(input, owned), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents WHERE tags > ?", 10, (query, previous) -> {
            if (previous == null) {
                query.setArray(1, input);
            }
        })) {
            assertEquals(2, pages.count());
        }

        verify(mockPreparedStatement, times(3)).executeQuery();
        verify(input, never()).free();
        verify(owned, times(1)).free();
    }

    // The driver returned the handle in the first page. The type handler of a property that lends it for the second one owns it.
    @Test
    void queryByPage_handleOfASkippedPageLentByATypeHandlerForTheNextPage_isNotFreed() throws SQLException {
        final java.sql.Blob shared = mock(java.sql.Blob.class);
        final java.sql.Blob owned = mock(java.sql.Blob.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("borrowed");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        for (final ResultSet page : List.of(first, second, last)) {
            when(page.getMetaData()).thenReturn(mockResultSetMetaData);
        }
        when(first.next()).thenReturn(true, false);
        when(first.getBlob(1)).thenReturn(shared);
        when(second.next()).thenReturn(true, false);
        when(second.getBlob(1)).thenReturn(owned);
        when(second.getBlob("borrowed")).thenReturn(shared);
        when(mockPreparedStatement.executeQuery()).thenReturn(first, second, last);

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT payload, borrowed FROM documents", 10, (query, previous) -> {
        }, Jdbc.ResultExtractor.toDataset(DaoImplAnnotatedResultTest.HandleRow.class))) {
            assertEquals(2, pages.count());
        }

        verify(second).getBlob("borrowed");
        verify(shared, never()).free();
        verify(owned, times(1)).free();
    }

    // A driver can return the handle bound from the skipped page once more. It then belongs to the page it came with.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryByPage_handleOfASkippedPageReturnedByTheNextPage_livesAsLongAsThatPage(final boolean delivered) throws SQLException {
        final java.sql.Array echoed = mock(java.sql.Array.class);
        final java.sql.Array other = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(echoed, other), arrayPage(echoed), arrayPage());

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents WHERE tags > ?", 10, (query, previous) -> {
            if (previous != null) {
                query.setArray(1, previous.<java.sql.Array> get(0, 0));
            }
        })) {
            final ObjIteratorEx<Dataset> iterator = (ObjIteratorEx<Dataset>) Stream.iteratorWithoutCloseWarning(pages);
            iterator.advance(1);
            assertTrue(iterator.hasNext());
            verify(other, times(1)).free();
            verify(echoed, never()).free();

            if (delivered) {
                assertSame(echoed, iterator.next().get(0, 0));
                assertFalse(iterator.hasNext());
            }
        }

        verify(other, times(1)).free();
        verify(echoed, times(delivered ? 0 : 1)).free();
    }

    @Test
    void queryByPage_directCountOfCustomExtractorPages_leavesTheirHandlesAlone() throws SQLException {
        final java.sql.Array custom = mock(java.sql.Array.class);
        stubArrayPages(arrayPage(custom), arrayPage());
        final Jdbc.ResultExtractor<List<Object>> extractor = rows -> {
            final List<Object> values = new ArrayList<>();
            while (rows.next()) {
                values.add(rows.getObject(1));
            }
            return values;
        };

        try (Stream<List<Object>> pages = JdbcUtil.queryByPage(mockConnection, "SELECT tags FROM documents", 10, (query, previous) -> {
        }, extractor)) {
            assertEquals(1, pages.count());
        }

        // A custom extractor may return values it does not own.
        verify(custom, never()).free();
    }

    @lombok.Data
    public static class PageDoc {
        private java.sql.Blob content;
    }

    // Pages of one bean each, followed by an empty page.
    private void stubBeanPages(final java.sql.Blob... handles) throws SQLException {
        final List<ResultSet> pages = new ArrayList<>();
        for (final java.sql.Blob handle : handles) {
            final ResultSet page = arrayPage();
            when(page.next()).thenReturn(true, false);
            when(page.getBlob(1)).thenReturn(handle);
            pages.add(page);
        }
        pages.add(arrayPage());
        stubArrayPages(pages.toArray(new ResultSet[0]));
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("content");
    }

    private Stream<List<PageDoc>> beanPages(final boolean labels, final Jdbc.BiParametersSetter<AbstractQuery, List<PageDoc>> setter) {
        final String sql = "SELECT content FROM documents WHERE content > ?";
        return labels ? JdbcUtil.queryByPage(mockConnection, sql, 10, setter, Jdbc.BiResultExtractor.toList(PageDoc.class))
                : JdbcUtil.queryByPage(mockConnection, sql, 10, setter, Jdbc.ResultExtractor.toList(PageDoc.class));
    }

    // Only the bean mapper knows the handles in such a page: its shape does not tell them, unlike that of a Dataset.
    @ParameterizedTest
    @CsvSource({ "count, false", "count, true", "step, false", "closeAfterHasNext, false", "closeAfterHasNext, true", "queryCloseFails, false",
            "closedByQueryClose, false" })
    void queryByPage_beanPagesNobodyReceives_releaseTheirHandles(final String ending, final boolean labels) throws SQLException {
        final java.sql.Blob first = mock(java.sql.Blob.class);
        final java.sql.Blob second = mock(java.sql.Blob.class);
        final IllegalStateException failure = new IllegalStateException("query close");
        final AtomicReference<Stream<List<PageDoc>>> opened = new AtomicReference<>();
        stubBeanPages(first, second);

        try (Stream<List<PageDoc>> pages = beanPages(labels, (query, previous) -> {
            if (previous != null) {
                // Still usable as the cursor of this query.
                verify(previous.get(0).getContent(), never()).free();
            } else if ("queryCloseFails".equals(ending)) {
                query.closeAfterExecution(false);
                query.onClose(() -> {
                    throw failure;
                });
            } else if ("closedByQueryClose".equals(ending)) {
                query.onClose(() -> opened.get().close());
            }
        })) {
            opened.set(pages);
            switch (ending) {
                case "count" -> assertEquals(2, pages.count());
                case "step" -> assertSame(first, pages.step(2).toList().get(0).get(0).getContent());
                case "closeAfterHasNext" -> assertTrue(Stream.iteratorWithoutCloseWarning(pages).hasNext());
                case "queryCloseFails" -> assertSame(failure, assertThrows(IllegalStateException.class, pages::toList));
                default -> assertTrue(pages.toList().isEmpty());
            }
        }

        final boolean counted = "count".equals(ending);
        final boolean stepped = "step".equals(ending);
        verify(first, times(stepped ? 0 : 1)).free();
        verify(second, times(counted || stepped ? 1 : 0)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "closeAfterHasNext" })
    void queryByPage_handleBoundByTheCallerInABeanPage_isNotFreed(final String ending) throws SQLException {
        final java.sql.Blob bound = mock(java.sql.Blob.class);
        stubBeanPages(bound);

        try (Stream<List<PageDoc>> pages = beanPages(false, (query, previous) -> query.setBlob(1, bound))) {
            if ("count".equals(ending)) {
                assertEquals(1, pages.count());
            } else {
                assertTrue(Stream.iteratorWithoutCloseWarning(pages).hasNext());
            }
        }

        verify(bound, never()).free();
    }

    // The merge reads the handles into a Dataset first, which does not know who owns a handle the driver returns again.
    @ParameterizedTest
    @ValueSource(strings = { "count", "closeAfterHasNext" })
    void queryByPage_mergedPagesNobodyReceives_releaseOnlyTheirOwnHandles(final String ending) throws SQLException {
        final java.sql.Blob bound = mock(java.sql.Blob.class);
        final java.sql.Blob delivered = mock(java.sql.Blob.class);
        final java.sql.Blob own = mock(java.sql.Blob.class);
        stubBeanPages(delivered, own, bound, delivered);

        try (Stream<List<PageDoc>> pages = JdbcUtil.queryByPage(mockConnection, "SELECT content FROM documents WHERE content > ?", 10,
                (query, previous) -> query.setBlob(1, bound), Jdbc.ResultExtractor.toMergedList(PageDoc.class, "content"))) {
            final ObjIteratorEx<List<PageDoc>> iterator = (ObjIteratorEx<List<PageDoc>>) Stream.iteratorWithoutCloseWarning(pages);
            assertSame(delivered, iterator.next().get(0).getContent());
            if ("count".equals(ending)) {
                assertEquals(3, iterator.count());
            } else {
                iterator.advance(2);
                assertTrue(iterator.hasNext());
            }
        }

        verify(own).free();
        verify(bound, never()).free();
        verify(delivered, never()).free();
    }

    // A later page that nobody receives can hold a handle of an earlier page. It is the caller's if that page was delivered.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryByPage_handleReturnedByTwoBeanPages_isNotFreedUnderItsReceiverOrTwice(final boolean delivered) throws SQLException {
        final java.sql.Blob echoed = mock(java.sql.Blob.class);
        stubBeanPages(echoed, echoed);

        try (Stream<List<PageDoc>> pages = beanPages(false, (query, previous) -> {
        })) {
            final ObjIteratorEx<List<PageDoc>> iterator = (ObjIteratorEx<List<PageDoc>>) Stream.iteratorWithoutCloseWarning(pages);
            if (delivered) {
                assertSame(echoed, iterator.next().get(0).getContent());
            } else {
                iterator.advance(1);
            }
            assertTrue(iterator.hasNext());
            verify(echoed, never()).free();
        }

        verify(echoed, times(delivered ? 0 : 1)).free();
    }

    @ParameterizedTest
    @CsvSource({ "1, false", "2, false", "3, false", "3, true" })
    void queryByPage_handleReturnedByEveryCountedBeanPage_isFreedOnce(final int count, final boolean labels) throws SQLException {
        final java.sql.Blob echoed = mock(java.sql.Blob.class);
        final java.sql.Blob[] handles = new java.sql.Blob[count];
        Arrays.fill(handles, echoed);
        stubBeanPages(handles);

        try (Stream<List<PageDoc>> pages = beanPages(labels, (query, previous) -> verify(echoed, never()).free())) {
            assertEquals(count, pages.count());
        }

        verify(echoed).free();
    }

    @lombok.Data
    public static class LendingPageDoc {
        private java.sql.Blob content;
        private java.sql.Blob shared;
    }

    // The custom getter can hand out the locator that the driver returned for the page before. It then keeps it.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryByPage_handleOfASkippedPageLentForTheNextPage_isNotFreed(final boolean counted) throws SQLException {
        final java.sql.Blob lent = mock(java.sql.Blob.class);
        stubBeanPages(lent, null);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("shared");
        final AtomicInteger reads = new AtomicInteger();
        final Jdbc.BiRowMapper<LendingPageDoc> mapper = Jdbc.BiRowMapper.builder()
                .get("shared", (rs, column) -> reads.getAndIncrement() == 0 ? null : lent)
                .to(LendingPageDoc.class);

        try (Stream<List<LendingPageDoc>> pages = JdbcUtil.queryByPage(mockConnection, "SELECT content, shared FROM documents", 10, (query, previous) -> {
        }, Jdbc.BiResultExtractor.toList(mapper))) {
            if (counted) {
                assertEquals(2, pages.count());
            } else {
                assertSame(lent, pages.skip(1).first().get().get(0).getShared());
            }
        }

        assertEquals(2, reads.get());
        verify(lent, never()).free();
    }

    @lombok.Data
    public static class PageStreamDoc {
        private java.io.BufferedInputStream content;
    }

    // The mapper opens this stream on the locator the driver returned. Closing the stream also frees the locator.
    @Test
    void queryByPage_streamOpenedForASkippedBeanPage_isClosed() throws SQLException {
        final AtomicInteger closed = new AtomicInteger();
        final java.sql.Blob locator = mock(java.sql.Blob.class);
        when(locator.getBinaryStream()).thenAnswer(call -> new java.io.ByteArrayInputStream(new byte[] { 1 }) {
            @Override
            public void close() {
                closed.incrementAndGet();
            }
        });
        final ResultSet first = arrayPage();
        when(first.next()).thenReturn(true, false);
        when(first.getBlob(1)).thenReturn(locator);
        final ResultSet last = arrayPage();
        stubArrayPages(first, last);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("content");

        try (Stream<List<PageStreamDoc>> pages = JdbcUtil.queryByPage(mockConnection, "SELECT content FROM documents", 10, (query, previous) -> {
            if (previous != null) {
                assertNotNull(previous.get(0).getContent());
                assertEquals(0, closed.get());
            }
        }, Jdbc.BiResultExtractor.toList(BiRowMapper.builder().get("content", Jdbc.ColumnGetter.GET_BLOB).to(PageStreamDoc.class)))) {
            assertEquals(1, pages.count());
        }

        assertEquals(1, closed.get());
        verify(locator).free();
    }

    @Test
    void queryByPage_deliveredBeanPages_keepTheirHandles() throws SQLException {
        final java.sql.Blob first = mock(java.sql.Blob.class);
        final java.sql.Blob second = mock(java.sql.Blob.class);
        stubBeanPages(first, second);

        try (Stream<List<PageDoc>> pages = beanPages(false, (query, previous) -> {
        })) {
            assertEquals(List.of(first, second), pages.map(page -> page.get(0).getContent()).toList());
        }

        verify(first, never()).free();
        verify(second, never()).free();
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

    private static ObjIteratorEx<Integer> rowIterator(final ResultSet rs, final int variant) {
        return switch (variant) {
            case 0 -> JdbcUtil.iterate(rs, (RowMapper<Integer>) row -> 1);
            case 1 -> JdbcUtil.iterate(rs, row -> true, row -> 1);
            case 2 -> JdbcUtil.iterate(rs, (BiRowMapper<Integer>) (row, labels) -> 1);
            default -> JdbcUtil.iterate(rs, (row, labels) -> true, (row, labels) -> 1);
        };
    }

    // ---- Row Iterator Column Label Retry & Deferral ----

    @Test
    void iterateBiRowFilterDefersColumnLabelsOnEmptyResultSet() throws SQLException {
        final ResultSet emptyRs = mock(ResultSet.class);
        when(emptyRs.next()).thenReturn(false);

        final var iter = JdbcUtil.iterate(emptyRs, (rs, labels) -> true, (rs, labels) -> labels.size());
        assertFalse(iter.hasNext());
        verify(emptyRs, never()).getMetaData();
    }

    private static ResultSet twoRowsWithFailingMetadata(final AtomicInteger cursorRow, final int metadataFailures) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        final AtomicInteger failuresLeft = new AtomicInteger(metadataFailures);
        when(rs.next()).thenAnswer(inv -> cursorRow.incrementAndGet() <= 2);
        when(rs.getInt(1)).thenAnswer(inv -> cursorRow.get());
        when(rs.getMetaData()).thenAnswer(inv -> {
            if (failuresLeft.getAndDecrement() > 0) {
                throw new SQLException("transient metadata failure");
            }

            return metaData;
        });
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("id");

        return rs;
    }

    @Test
    void iterateBiRowFilterKeepsRowWhenColumnLabelReadFails() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 2);
        final List<Integer> filtered = new ArrayList<>();

        final var iter = JdbcUtil.iterate(rs, (r, labels) -> {
            filtered.add(r.getInt(1));
            return true;
        }, (r, labels) -> labels.get(0) + "=" + r.getInt(1));

        assertThrows(UncheckedSQLException.class, iter::hasNext);
        assertThrows(UncheckedSQLException.class, iter::next);
        assertEquals(1, cursorRow.get(), "a retry must not advance past the row whose labels could not be read");
        assertEquals(List.of(), filtered);

        assertTrue(iter.hasNext());
        assertEquals(1, cursorRow.get());
        assertEquals("id=1", iter.next());
        assertEquals("id=2", iter.next());
        assertFalse(iter.hasNext());
        assertEquals(List.of(1, 2), filtered, "each row is filtered once");
        verify(rs, times(3)).next();
        verify(rs, times(3)).getMetaData();
    }

    @Test
    void iterateBiRowFilterStillSkipsRejectedRowsAfterColumnLabelReadFailure() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);

        final var iter = JdbcUtil.iterate(rs, (r, labels) -> r.getInt(1) == 2, (r, labels) -> labels.get(0) + "=" + r.getInt(1));

        assertThrows(UncheckedSQLException.class, iter::hasNext);
        assertEquals("id=2", iter.next());
        assertFalse(iter.hasNext());
        assertFalse(iter.hasNext());
        verify(rs, times(3)).next();
    }

    @Test
    void iterateBiRowMapperKeepsRowWhenColumnLabelReadFails() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);
        final BiRowMapper<String> rowMapper = (r, labels) -> labels.get(0) + "=" + r.getInt(1);

        final var iter = JdbcUtil.iterate(rs, rowMapper);

        assertTrue(iter.hasNext());
        assertThrows(UncheckedSQLException.class, iter::next);
        assertEquals(1, cursorRow.get());

        assertTrue(iter.hasNext());
        assertEquals(1, cursorRow.get(), "a retry must not advance past the row whose labels could not be read");
        assertEquals("id=1", iter.next());
        assertEquals("id=2", iter.next());
        assertFalse(iter.hasNext());
        verify(rs, times(3)).next();
    }

    @Test
    void iterateBiRowMapperCountsPendingRowAfterColumnLabelReadFailure() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);
        final BiRowMapper<String> rowMapper = (r, labels) -> labels.get(0) + "=" + r.getInt(1);

        final var iter = JdbcUtil.iterate(rs, rowMapper);

        assertThrows(UncheckedSQLException.class, iter::next);
        assertEquals(2, iter.count());
    }

    // ---- Stream Reference Retention & QueryByPage Parsing ----

    private static final String PAGE_SQL = "SELECT id FROM stream_page_item WHERE id > :lastId ORDER BY id LIMIT 2";
    private static final List<Integer> EMPTY_PAGE = Collections.unmodifiableList(new ArrayList<>());

    enum PageQueryOverload {
        DATA_SOURCE_RESULT_EXTRACTOR, DATA_SOURCE_BI_RESULT_EXTRACTOR, CONNECTION_RESULT_EXTRACTOR, CONNECTION_BI_RESULT_EXTRACTOR;

        @SuppressWarnings("rawtypes")
        Stream<List<Integer>> open(final DataSource dataSource, final Connection conn, final AtomicInteger pageQueries) {
            final Jdbc.BiParametersSetter<AbstractQuery, List<Integer>> afterLastId = (q, prev) -> {
                pageQueries.incrementAndGet();
                ((NamedQuery) q).setInt("lastId", prev == null || prev.isEmpty() ? 0 : prev.get(prev.size() - 1));
            };
            final Jdbc.ResultExtractor<List<Integer>> extractor = rs -> {
                final List<Integer> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getInt(1));
                }
                return ids.isEmpty() ? EMPTY_PAGE : ids;
            };
            final Jdbc.BiResultExtractor<List<Integer>> biExtractor = (rs, columnLabels) -> extractor.apply(rs);

            return switch (this) {
                case DATA_SOURCE_RESULT_EXTRACTOR -> JdbcUtil.queryByPage(dataSource, PAGE_SQL, 2, afterLastId, extractor);
                case DATA_SOURCE_BI_RESULT_EXTRACTOR -> JdbcUtil.queryByPage(dataSource, PAGE_SQL, 2, afterLastId, biExtractor);
                case CONNECTION_RESULT_EXTRACTOR -> JdbcUtil.queryByPage(conn, PAGE_SQL, 2, afterLastId, extractor);
                case CONNECTION_BI_RESULT_EXTRACTOR -> JdbcUtil.queryByPage(conn, PAGE_SQL, 2, afterLastId, biExtractor);
            };
        }
    }

    private static JdbcDataSource newH2DataSource(final String name) {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + System.nanoTime());
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static boolean retains(final Stream<?> stream, final Iterator<?> iterator, final Object target) throws IllegalAccessException {
        final Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<Object> pending = new ArrayList<>();
        pending.add(stream);
        pending.add(iterator);

        while (!pending.isEmpty()) {
            final Object obj = pending.remove(pending.size() - 1);

            if (obj == null || !visited.add(obj)) {
                continue;
            }

            if (obj == target) {
                return true;
            } else if (obj instanceof Object[] array) {
                pending.addAll(Arrays.asList(array));
            } else if (obj instanceof Collection<?> collection) {
                pending.addAll(collection);
            } else if (obj.getClass().getName().startsWith("com.landawn.abacus.")) {
                for (Class<?> cls = obj.getClass(); cls != null && cls.getName().startsWith("com.landawn.abacus."); cls = cls.getSuperclass()) {
                    for (final Field field : cls.getDeclaredFields()) {
                        if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                            field.setAccessible(true);
                            pending.add(field.get(obj));
                        }
                    }
                }
            }
        }

        return false;
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void rowStreamReleasesItsBorrowedCursorAndMapper(final boolean closeEarly) throws Exception {
        final DataSource ds = newH2DataSource("row_stream_retains");
        final BiRowMapper<Integer> mapper = (rs, labels) -> rs.getInt(1);
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet cursor = stmt.executeQuery("SELECT 1");
             Stream<Integer> rows = JdbcUtil.stream(cursor, mapper)) {
            final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
            assertTrue(retains(rows, iterator, cursor));
            assertTrue(retains(rows, iterator, mapper));
            assertEquals(1, iterator.next());

            if (closeEarly) {
                rows.close();
            } else {
                assertFalse(iterator.hasNext());
            }

            assertFalse(retains(rows, iterator, cursor));
            assertFalse(retains(rows, iterator, mapper));
            assertFalse(cursor.isClosed());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closedMultiResultStreamReleasesItsStatementAndExtractor(final boolean withLabels) throws Exception {
        final DataSource ds = newH2DataSource("multi_result_retains");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            assertTrue(stmt.execute("SELECT 1"));
            final Jdbc.ResultExtractor<Integer> plain = rs -> rs.next() ? rs.getInt(1) : 0;
            final Jdbc.BiResultExtractor<Integer> labeled = (rs, labels) -> plain.apply(rs);
            try (Stream<Integer> rows = withLabels ? JdbcUtil.streamAllResultSets(stmt, labeled) : JdbcUtil.streamAllResultSets(stmt, plain)) {
                final Iterator<Integer> iterator = Stream.iteratorWithoutCloseWarning(rows);
                final Object extractor = withLabels ? labeled : plain;
                assertTrue(iterator.hasNext());
                assertTrue(retains(rows, iterator, stmt));
                assertTrue(retains(rows, iterator, extractor));

                rows.close();

                assertFalse(iterator.hasNext());
                assertThrows(NoSuchElementException.class, iterator::next);
                assertFalse(retains(rows, iterator, stmt));
                assertFalse(retains(rows, iterator, extractor));
                assertFalse(stmt.isClosed());
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void queryByPageReleasesPageOnEarlyClose(final PageQueryOverload overload) throws Exception {
        final DataSource ds = newH2DataSource("page_early_close");
        try (Connection anchor = ds.getConnection()) {
            JdbcUtil.execute(anchor, "CREATE TABLE stream_page_item (id INT PRIMARY KEY, name VARCHAR(64))");
            JdbcUtil.executeUpdate(anchor, "INSERT INTO stream_page_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            try (Connection conn = ds.getConnection();
                 Stream<List<Integer>> pages = overload.open(ds, conn, new AtomicInteger())) {
                final Iterator<List<Integer>> iter = Stream.iteratorWithoutCloseWarning(pages);
                final List<Integer> first = iter.next();
                assertEquals(List.of(1, 2), first);
                assertTrue(retains(pages, iter, first), "held for the parameter setter of the next page");

                pages.close();
                assertFalse(retains(pages, iter, first), "close() releases the last page");
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void queryByPageReleasesPageOnExhaustion(final PageQueryOverload overload) throws Exception {
        final DataSource ds = newH2DataSource("page_exhaustion");
        try (Connection anchor = ds.getConnection()) {
            JdbcUtil.execute(anchor, "CREATE TABLE stream_page_item (id INT PRIMARY KEY, name VARCHAR(64))");
            JdbcUtil.executeUpdate(anchor, "INSERT INTO stream_page_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            final AtomicInteger pageQueries = new AtomicInteger();

            try (Connection conn = ds.getConnection();
                 Stream<List<Integer>> pages = overload.open(ds, conn, pageQueries)) {
                final Iterator<List<Integer>> iter = Stream.iteratorWithoutCloseWarning(pages);
                final List<List<Integer>> all = new ArrayList<>();

                while (iter.hasNext()) {
                    final List<Integer> page = iter.next();
                    assertTrue(retains(pages, iter, page), "held for the parameter setter of the next page");
                    all.add(page);
                }

                assertEquals(List.of(List.of(1, 2), List.of(3)), all);
                assertEquals(3, pageQueries.get(), "two pages and the empty one that ends the stream");
                for (final List<Integer> page : all) {
                    assertFalse(retains(pages, iter, page), "exhaustion releases every emitted page");
                }
                assertFalse(retains(pages, iter, EMPTY_PAGE), "the page that ends the stream is not kept");
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void queryByPageParsesNamedSqlOnce(final PageQueryOverload overload) throws Exception {
        final DataSource ds = newH2DataSource("page_parse_once");
        try (Connection anchor = ds.getConnection()) {
            JdbcUtil.execute(anchor, "CREATE TABLE stream_page_item (id INT PRIMARY KEY, name VARCHAR(64))");
            JdbcUtil.executeUpdate(anchor, "INSERT INTO stream_page_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            final AtomicInteger pageQueries = new AtomicInteger();

            try (Connection conn = ds.getConnection();
                 MockedStatic<ParsedSql> parsedSql = mockStatic(ParsedSql.class, CALLS_REAL_METHODS)) {
                assertEquals(List.of(List.of(1, 2), List.of(3)), overload.open(ds, conn, pageQueries).toList());
                assertEquals(3, pageQueries.get(), "two pages and the empty one that ends the stream");
                parsedSql.verify(() -> ParsedSql.parse(PAGE_SQL), times(1));
            }
        }
    }

    // ---- iterateAllResultSets: Closed Statement, Iterator Close, Streaming Detection & Interrupt ----

    @Test
    void supportsMultipleOpenResults_handlesUndeclaredInterruptedExceptionAndRestoresFlag() throws Exception {
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        doAnswer(inv -> {
            throw new InterruptedException("probe interrupted");
        }).when(meta).supportsMultipleOpenResults();

        final Method method = JdbcUtil.class.getDeclaredMethod("supportsMultipleOpenResults", Statement.class);
        method.setAccessible(true);
        try {
            final boolean result = (boolean) method.invoke(null, stmt);
            assertTrue(result);
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeDoesNotAskAClosedStatementForItsUnconsumedResult() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.isClosed()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(new SQLException("Statement is closed"));

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);
        iter.closeResource();

        verify(stmt, never()).getResultSet();
        assertFalse(iter.hasNext());
    }

    @Test
    void closeStillClosesTheUnconsumedResultOfAnOpenStatement() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet current = mock(ResultSet.class);
        when(stmt.getResultSet()).thenReturn(current);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);
        iter.closeResource();

        verify(current).close();
        assertFalse(iter.hasNext());
    }

    private static Answer<Boolean> throwingBoolean(final Throwable failure) {
        return inv -> {
            throw failure;
        };
    }

    private static Statement streamingStatement(final ResultSet current) throws SQLException {
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        when(stmt.getResultSet()).thenReturn(current);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        return stmt;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void multiResultStreamPreservesExtractorFailureWhenDrainingAlsoFails(final boolean withLabels) throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        final IllegalStateException extraction = new IllegalStateException("cannot map this result");
        final SQLException drain = new SQLException("later result failed");
        when(current.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        when(stmt.getMoreResults()).thenThrow(drain);

        final Stream<Integer> stream = withLabels ? JdbcUtil.streamAllResultSets(stmt, (rows, labels) -> {
            throw extraction;
        }) : JdbcUtil.streamAllResultSets(stmt, rows -> {
            throw extraction;
        });

        try (stream) {
            verify(stmt, never()).getResultSet();
            assertSame(extraction, assertThrows(IllegalStateException.class, stream::toList));
        }

        assertEquals(1, extraction.getSuppressed().length);
        assertSame(drain, ((UncheckedSQLException) extraction.getSuppressed()[0]).getCause());
        verify(current).close();
        verify(stmt, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "drain", "advance", "count" })
    void failedTraversalStillClosesTheLastStreamingDelegate(final String phase) throws SQLException {
        final ResultSet result = mock(ResultSet.class);
        final Statement stmt = streamingStatement(result);
        final SQLException failure = new SQLException(phase);
        switch (phase) {
            case "drain" -> when(result.next()).thenThrow(failure).thenReturn(false);
            case "advance" -> when(stmt.getMoreResults()).thenThrow(failure).thenReturn(false);
            case "count" -> when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(-1);
            default -> throw new AssertionError(phase);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        iterator.next();
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        iterator.closeResource();
        iterator.closeResource();
        verify(stmt, times(phase.equals("advance") ? 2 : 1)).getMoreResults();
        verify(result).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void firstLookupDuringCloseStillReleasesTheStreamingCursor(final boolean startsWithRows) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(rows);
        final SQLException failure = new SQLException("lookup failed");
        if (startsWithRows) {
            when(stmt.getResultSet()).thenThrow(failure).thenReturn(rows);
        } else {
            when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(0, -1);
            when(stmt.getMoreResults()).thenReturn(true, false);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, startsWithRows);
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        iterator.closeResource();
        verify(stmt, times(startsWithRows ? 2 : 1)).getResultSet();
        verify(stmt, times(startsWithRows ? 1 : 2)).getMoreResults();
        verify(rows).next();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retryOfAnUnconsumedCursorStillHonorsTheNullCursorRule(final boolean advancePastNull) throws SQLException {
        final Statement stmt = streamingStatement(null);
        final SQLException failure = new SQLException("lookup failed");
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(null);
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true, advancePastNull);

        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(2)).getResultSet();
        verify(stmt, times(advancePastNull ? 1 : 0)).getMoreResults();
        verify(stmt).getUpdateCount();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aNullCursorOnRetryAfterFailedTraversalChecksTheCountBeforeAdvancing(final boolean atEnd) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(null);
        final SQLException failure = new SQLException("cursor lookup");
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(null, rows);
        when(stmt.getUpdateCount()).thenReturn(atEnd ? -1 : 0, -1);
        when(stmt.getMoreResults()).thenReturn(true, false);

        try (Stream<Integer> stream = JdbcUtil.streamAllResultSets(stmt, rs -> 1)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
        }

        verify(stmt, times(atEnd ? 1 : 2)).getUpdateCount();
        verify(stmt, times(atEnd ? 0 : 2)).getMoreResults();
        verify(rows, times(atEnd ? 0 : 1)).next();
        verify(rows, times(atEnd ? 0 : 1)).close();
        verify(stmt, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closingBeforeTraversalDoesNotReadACursorAlreadyClosedByTheCaller(final boolean advancePastNull) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(rows);
        when(rows.isClosed()).thenReturn(true);
        when(rows.next()).thenThrow(new SQLException("closed cursor"));

        JdbcUtil.iterateAllResultSets(stmt, true, advancePastNull).closeResource();

        verify(rows, never()).next();
        verify(stmt).getMoreResults();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void unsuccessfulRetryDuringCloseDoesNotRestartCleanup(final boolean cursor) throws SQLException {
        final Statement stmt = streamingStatement(null);
        final SQLException first = new SQLException("lookup");
        final SQLException second = new SQLException("retry");
        if (cursor) {
            when(stmt.getResultSet()).thenThrow(first, second);
        } else {
            when(stmt.getUpdateCount()).thenThrow(first, second);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, cursor);
        assertSame(first, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        assertSame(second, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(cursor ? 2 : 0)).getResultSet();
        verify(stmt, times(cursor ? 0 : 2)).getUpdateCount();
        verify(stmt, never()).getMoreResults();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retryingATrailingCountNeverAdvancesPastMinusOne(final boolean end) throws SQLException {
        final ResultSet first = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        final Statement stmt = streamingStatement(first);
        final SQLException failure = new SQLException("trailing count");
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(end ? -1 : 0, -1);
        when(stmt.getMoreResults()).thenReturn(false, true, false);
        when(stmt.getResultSet()).thenReturn(first, last);

        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        assertTrue(iterator.hasNext());
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(end ? 2 : 3)).getUpdateCount();
        verify(stmt, times(end ? 1 : 3)).getMoreResults();
        verify(first, times(end ? 1 : 0)).close();
        verify(last, times(end ? 0 : 1)).next();
        verify(last, times(end ? 0 : 1)).close();
    }

    @Test
    void laterLookupFailuresCannotReplaceTheFirstOneOrCauseUnboundedRetries() throws SQLException {
        final ResultSet first = mock(ResultSet.class);
        final Statement stmt = streamingStatement(first);
        final SQLException count = new SQLException("count");
        final SQLException claim = new SQLException("claim");
        final SQLException retry = new SQLException("retry");
        when(stmt.getUpdateCount()).thenThrow(count).thenReturn(0, -1);
        when(stmt.getMoreResults()).thenReturn(false, true, false);
        when(stmt.getResultSet()).thenReturn(first).thenThrow(claim, retry);

        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        final SQLException thrown = assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause();
        assertSame(count, thrown);
        assertEquals(List.of(claim, retry), List.of(thrown.getSuppressed()));
        verify(stmt, times(2)).getMoreResults();
        verify(stmt, times(3)).getResultSet();
        verify(first).close();
    }

    @Test
    void failingDiagnosticCannotPreventDrainingAStreamingCursor() throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        when(stmt.isClosed()).thenThrow(new SQLFeatureNotSupportedException("isClosed"));
        final AtomicInteger failures = new AtomicInteger();

        FailingLogAppender.withLoggerFailingOn("Failed to check whether the statement is closed", failures,
                () -> JdbcUtil.iterateAllResultSets(stmt, true).closeResource());

        assertTrue(failures.get() > 0);
        verify(current).next();
        verify(stmt).getMoreResults();
        verify(current).close();
    }

    @Test
    void closeReadsTheRemainingStreamedResultsWhenIsClosedFails() throws SQLException {
        for (final Throwable isClosedFailure : List.of(new SQLFeatureNotSupportedException("isClosed"), new AbstractMethodError("isClosed"),
                new IOException("undeclared"))) {
            final ResultSet current = mock(ResultSet.class);
            final Statement stmt = streamingStatement(current);
            when(stmt.isClosed()).thenAnswer(throwingBoolean(isClosedFailure));

            JdbcUtil.iterateAllResultSets(stmt, true).closeResource();

            verify(current).next();
            verify(stmt).getMoreResults();
            verify(current).close();
        }
    }

    @Test
    void closeRestoresTheInterruptStatusOfAnInterruptedIsClosedAndReadsTheResults() throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        when(stmt.isClosed()).thenAnswer(throwingBoolean(new InterruptedException("isClosed")));

        try {
            JdbcUtil.iterateAllResultSets(stmt, true).closeResource();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(stmt).getMoreResults();
    }

    @Test
    void closePropagatesAVirtualMachineErrorFromIsClosed() throws SQLException {
        final StackOverflowError vmError = new StackOverflowError("isClosed");
        final Statement stmt = streamingStatement(mock(ResultSet.class));
        when(stmt.isClosed()).thenThrow(vmError);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);

        assertSame(vmError, assertThrows(StackOverflowError.class, iter::closeResource));
        verify(stmt, never()).getMoreResults();
    }

    @Test
    void closeReadsNothingOfAClosedStatement() throws SQLException {
        final Statement stmt = streamingStatement(mock(ResultSet.class));
        when(stmt.isClosed()).thenReturn(true);

        JdbcUtil.iterateAllResultSets(stmt, true).closeResource();

        verify(stmt, never()).getMoreResults();
        verify(stmt, never()).getResultSet();
    }

    @Test
    void close_unconsumedResultLookupFails_stillEndsTheIterator() throws SQLException {
        final Statement statement = mock(Statement.class);
        when(statement.getResultSet()).thenThrow(new SQLException("cursor unavailable"));
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);

        iterator.closeResource();

        assertFalse(iterator.hasNext());
        assertFalse(JdbcUtil.hasReachedEndOfResults(iterator));
        verify(statement).getResultSet();
        verify(statement, never()).close();
    }

    @ParameterizedTest(name = "isClosed is unimplemented: {0}")
    @ValueSource(booleans = { false, true })
    void advance_resultSetClosureCannotBeObserved_keepsTheDeliveredResult(final boolean unimplemented) throws SQLException {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final ResultSet cursor = mock(ResultSet.class);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.supportsMultipleOpenResults()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(cursor);
        when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(cursor.isClosed()).thenThrow(unimplemented ? new AbstractMethodError("isClosed") : new SQLFeatureNotSupportedException("isClosed"));

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet delivered = iterator.next()) {
            assertFalse(iterator.hasNext());
            verify(statement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            verify(statement, never()).getMoreResults();
            verify(cursor, never()).close();
        } finally {
            iterator.closeResource();
        }
        verify(cursor).close();
    }

    @Test
    void isStatementKnownClosedIsTrueOnlyForAStatementReportingItselfClosed() throws SQLException {
        final Statement closed = mock(Statement.class);
        when(closed.isClosed()).thenReturn(true);
        assertTrue(JdbcUtil.isStatementKnownClosed(closed));

        final Statement open = mock(Statement.class);
        assertFalse(JdbcUtil.isStatementKnownClosed(open));

        final Statement failing = mock(Statement.class);
        when(failing.isClosed()).thenThrow(new SQLException("closed?"));
        assertFalse(JdbcUtil.isStatementKnownClosed(failing));
    }

    @Test
    void failingStreamingDetectionCountsAsNotStreamedAndIsNotRepeated() throws SQLException {
        final IllegalStateException detectionFailure = new IllegalStateException("pool proxy closed");
        final Statement stmt = mock(Statement.class);
        when(stmt.getFetchSize()).thenThrow(detectionFailure);
        when(stmt.getUpdateCount()).thenReturn(3);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);

        iter.closeResource();
        assertFalse(JdbcUtil.streamsMySqlResults(iter));
        verify(stmt, times(1)).getFetchSize();

        final OutOfMemoryError vmError = new OutOfMemoryError("detection");
        final Statement vmStmt = mock(Statement.class);
        when(vmStmt.getFetchSize()).thenThrow(vmError);
        when(vmStmt.getUpdateCount()).thenReturn(3);

        assertSame(vmError, assertThrows(OutOfMemoryError.class, JdbcUtil.iterateAllResultSets(vmStmt, false)::closeResource));
    }

    @Test
    void hasReachedEndOfResultsOnlyOnceHasNextFoundTheEnd() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.getUpdateCount()).thenReturn(5, -1);
        when(stmt.getMoreResults()).thenReturn(false);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);
        assertFalse(JdbcUtil.hasReachedEndOfResults(iter));

        assertFalse(iter.hasNext());
        assertTrue(JdbcUtil.hasReachedEndOfResults(iter));

        iter.closeResource();
        assertTrue(JdbcUtil.hasReachedEndOfResults(iter));
        verify(stmt, never()).getFetchSize();
    }

    @Test
    void hasReachedEndOfResultsIsFalseForAnIteratorClosedBeforeTheEnd() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.getUpdateCount()).thenReturn(5);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);
        iter.closeResource();

        assertFalse(iter.hasNext());
        assertFalse(JdbcUtil.hasReachedEndOfResults(iter));
    }

    @Test
    void hasReachedEndOfResultsIsFalseForAnotherIterator() {
        assertFalse(JdbcUtil.hasReachedEndOfResults(ObjIteratorEx.empty()));
        assertFalse(JdbcUtil.hasReachedEndOfResults(null));
    }

    @Test
    void streamsMySqlResultsIsFalseForAnotherIterator() {
        assertFalse(JdbcUtil.streamsMySqlResults(ObjIteratorEx.empty()));
        assertFalse(JdbcUtil.streamsMySqlResults(null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL Connector/J", "MySQL Connector Java" })
    void streamsMySqlResultsIsTrueForConnectorJStreamingStatement(final String driverName) throws SQLException {
        final Statement statement = streamingDriverStatement(driverName);
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, false);

        assertTrue(JdbcUtil.streamsMySqlResults(iterator));
        assertTrue(JdbcUtil.streamsMySqlResults(iterator));
        verify(statement, times(1)).getFetchSize();
    }

    @Test
    void streamsMySqlResultsIsFalseWithoutTheStreamingFetchSize() throws SQLException {
        final Statement statement = streamingDriverStatement("MySQL Connector/J");
        when(statement.getFetchSize()).thenReturn(0);

        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(statement, false)));
    }

    @Test
    void streamsMySqlResultsIsFalseForScrollableOrUpdatableStatement() throws SQLException {
        final Statement scrollable = streamingDriverStatement("MySQL Connector/J");
        when(scrollable.getResultSetType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(scrollable, false)));

        final Statement updatable = streamingDriverStatement("MySQL Connector/J");
        when(updatable.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_UPDATABLE);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(updatable, false)));
    }

    @Test
    void streamsMySqlResultsIsFalseForAnotherDriverOrUnidentifiedDriver() throws SQLException {
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(streamingDriverStatement("MariaDB Connector/J"), false)));
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(streamingDriverStatement(null), false)));

        final Statement noConnection = streamingDriverStatement("MySQL Connector/J");
        when(noConnection.getConnection()).thenReturn(null);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(noConnection, false)));

        final Statement failingMetadata = streamingDriverStatement("MySQL Connector/J");
        when(failingMetadata.getConnection().getMetaData()).thenThrow(new SQLException("closed"));
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(failingMetadata, false)));
    }

    @Test
    void lastStreamingCursorWarningCannotReplaceTheFailedRead() throws SQLException {
        final Statement stmt = streamingDriverStatement("MySQL Connector/J");
        final ResultSet rows = mock(ResultSet.class);
        when(stmt.getResultSet()).thenReturn(rows);
        final SQLException read = new SQLException("cannot get update count");
        final SQLException close = new SQLException("last cursor");
        final AssertionError diagnostic = new AssertionError("warning failed");
        when(stmt.getUpdateCount()).thenThrow(read);
        doThrow(close).when(rows).close();

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        iterator.next();
        assertSame(read, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, iterator::closeResource);
            assertSame(read, thrown.getCause());
            assertEquals(List.of(diagnostic), List.of(thrown.getSuppressed()));
            assertEquals(List.of(close), List.of(diagnostic.getSuppressed()));
        });
        verify(rows).close();
    }

    @Test
    void iterateAllResultSetsPreservesPrimarySqlExceptionWhenClosingLastStreamedResultThrowsError() throws SQLException {
        // Subcase 1: non-VM Error from closeLastStreamedResult(primaryFailure) is suppressed on UncheckedSQLException.
        final Statement stmt1 = streamingDriverStatement("MySQL Connector/J");
        final ResultSet rs1 = mock(ResultSet.class);
        when(stmt1.getResultSet()).thenReturn(rs1);
        when(rs1.next()).thenReturn(false);

        final SQLException primarySql1 = new SQLException("update-count-failed");
        final AssertionError closeError = new AssertionError("close-last-streamed-error");
        // 2nd hasNext() advances past first result -> getMoreResults() == false sets lastStreamedResult = previous,
        // then getUpdateCount() throws so lastStreamedResult stays held when closeResource() also hits getUpdateCount().
        when(stmt1.getMoreResults()).thenReturn(false);
        when(stmt1.getUpdateCount()).thenThrow(primarySql1);
        doThrow(closeError).when(rs1).close();

        final ObjIteratorEx<ResultSet> it1 = JdbcUtil.iterateAllResultSets(stmt1, true);
        assertTrue(it1.hasNext());
        final ResultSet first1 = it1.next();
        assertNotNull(first1);
        final UncheckedSQLException advanceEx1 = assertThrows(UncheckedSQLException.class, it1::hasNext);
        assertSame(primarySql1, advanceEx1.getCause());
        verify(rs1, never()).close();

        final UncheckedSQLException thrown1 = assertThrows(UncheckedSQLException.class, it1::closeResource);
        assertSame(primarySql1, thrown1.getCause());
        assertTrue(List.of(thrown1.getSuppressed()).contains(closeError),
                "non-VM Error from closeLastStreamedResult must be suppressed on UncheckedSQLException");
        verify(rs1).close();

        // Subcase 2: VirtualMachineError from closeLastStreamedResult(primaryFailure) takes precedence over UncheckedSQLException.
        final Statement stmt2 = streamingDriverStatement("MySQL Connector/J");
        final ResultSet rs2 = mock(ResultSet.class);
        when(stmt2.getResultSet()).thenReturn(rs2);
        when(rs2.next()).thenReturn(false);

        final SQLException primarySql2 = new SQLException("update-count-failed-2");
        final OutOfMemoryError closeOom = new OutOfMemoryError("close-last-streamed-oom");
        when(stmt2.getMoreResults()).thenReturn(false);
        when(stmt2.getUpdateCount()).thenThrow(primarySql2);
        doThrow(closeOom).when(rs2).close();

        final ObjIteratorEx<ResultSet> it2 = JdbcUtil.iterateAllResultSets(stmt2, true);
        assertTrue(it2.hasNext());
        assertNotNull(it2.next());
        final UncheckedSQLException advanceEx2 = assertThrows(UncheckedSQLException.class, it2::hasNext);
        assertSame(primarySql2, advanceEx2.getCause());
        verify(rs2, never()).close();

        final OutOfMemoryError thrown2 = assertThrows(OutOfMemoryError.class, it2::closeResource);
        assertSame(closeOom, thrown2);
        assertEquals(1, thrown2.getSuppressed().length);
        assertTrue(thrown2.getSuppressed()[0] instanceof UncheckedSQLException);
        assertSame(primarySql2, thrown2.getSuppressed()[0].getCause());
        verify(rs2).close();
    }

    @Test
    void unsupportedFeatureFallbacksInIterateAllResultSetsAndIsResultSetClosed() throws SQLException {
        final List<Throwable> unsupportedFailures = List.of(new SQLFeatureNotSupportedException("not supported"), new SQLException("sqlstate-0A000", "0A000"),
                new SQLException("sqlstate-HYC00", "HYC00"), new SQLException("sqlstate-S1C00", "S1C00"), new UnsupportedOperationException("unsupported"),
                new AbstractMethodError("legacy-jdbc"));

        // 1. JdbcUtil.isResultSetClosed(ResultSet)
        assertFalse(JdbcUtil.isResultSetClosed(null));
        final ResultSet closedRs = mock(ResultSet.class);
        when(closedRs.isClosed()).thenReturn(true);
        assertTrue(JdbcUtil.isResultSetClosed(closedRs));

        for (final Throwable unsupported : unsupportedFailures) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.isClosed()).thenThrow(unsupported);
            assertFalse(JdbcUtil.isResultSetClosed(rs), () -> "Expected false fallback for " + unsupported);
        }

        final ResultSet failingRs = mock(ResultSet.class);
        final SQLException connectionLoss = new SQLException("connection-lost", "08006");
        when(failingRs.isClosed()).thenThrow(connectionLoss);
        assertSame(connectionLoss, assertThrows(SQLException.class, () -> JdbcUtil.isResultSetClosed(failingRs)));

        // 2. JdbcUtil.iterateAllResultSets getMoreResults(Statement.KEEP_CURRENT_RESULT) fallback
        for (final Throwable unsupported : unsupportedFailures) {
            final Statement stmt = mock(Statement.class);
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData md = mock(DatabaseMetaData.class);
            final ResultSet rs1 = mock(ResultSet.class);
            final ResultSet rs2 = mock(ResultSet.class);

            when(stmt.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(md);
            when(md.supportsMultipleOpenResults()).thenReturn(true);
            when(stmt.getResultSet()).thenReturn(rs1, rs2);
            when(rs1.isClosed()).thenReturn(false);
            when(rs2.isClosed()).thenReturn(false);
            when(stmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(unsupported);
            when(stmt.getMoreResults()).thenReturn(true, false);
            when(stmt.getUpdateCount()).thenReturn(-1);

            final ObjIteratorEx<ResultSet> it = JdbcUtil.iterateAllResultSets(stmt, true);
            assertTrue(it.hasNext());
            assertNotNull(it.next());
            assertTrue(it.hasNext(), () -> "Expected fallback to getMoreResults() for " + unsupported);
            assertNotNull(it.next());
            assertFalse(it.hasNext());

            // KEEP_CURRENT_RESULT is attempted once, disabled after unsupported fallback, and not retried.
            verify(stmt, times(1)).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            verify(stmt, times(2)).getMoreResults();
        }

        // Non-unsupported SQLException from getMoreResults(KEEP_CURRENT_RESULT) must propagate without falling back.
        final Statement failingStmt = mock(Statement.class);
        final Connection failingConn = mock(Connection.class);
        final DatabaseMetaData failingMd = mock(DatabaseMetaData.class);
        final ResultSet firstRs = mock(ResultSet.class);
        final SQLException driverError = new SQLException("network-failure", "08006");

        when(failingStmt.getConnection()).thenReturn(failingConn);
        when(failingConn.getMetaData()).thenReturn(failingMd);
        when(failingMd.supportsMultipleOpenResults()).thenReturn(true);
        when(failingStmt.getResultSet()).thenReturn(firstRs);
        when(firstRs.isClosed()).thenReturn(false);
        when(failingStmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(driverError);

        final ObjIteratorEx<ResultSet> failingIt = JdbcUtil.iterateAllResultSets(failingStmt, true);
        assertTrue(failingIt.hasNext());
        assertNotNull(failingIt.next());
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, failingIt::hasNext);
        assertSame(driverError, thrown.getCause());
        verify(failingStmt, never()).getMoreResults();
    }

    private static Statement streamingDriverStatement(final String driverName) throws SQLException {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn(driverName);
        return statement;
    }

    @Test
    void skipAndRowIterator_coverCancellationDuringNextGetRowIsAfterLastAndFailedAbsolute() throws SQLException {
        // 1. skip(rs, 1, owner) where rs.next() cancels the iterator (second !rowsReleased(owner) == false).
        final ResultSet rs1 = mock(ResultSet.class);
        final var iter1 = JdbcUtil.iterate(rs1, rs -> rs.getObject(1));
        when(rs1.next()).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter1);
            return true;
        });
        iter1.advance(1);
        assertFalse(iter1.hasNext());

        // 2. skip(rs, 2, owner) where rs.getRow() cancels the iterator and throws SQLException (!rowsReleased false at catch).
        final ResultSet rs2 = mock(ResultSet.class);
        final var iter2 = JdbcUtil.iterate(rs2, rs -> rs.getObject(1));
        when(rs2.getRow()).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter2);
            throw new SQLException("getRow failed");
        });
        iter2.advance(2);
        assertFalse(iter2.hasNext());

        // 3. skip(rs, 2, owner) where getRow() == 0 and isAfterLast() cancels and returns false (rowsReleased true before forward check).
        final ResultSet rs3 = mock(ResultSet.class);
        final var iter3 = JdbcUtil.iterate(rs3, rs -> rs.getObject(1));
        when(rs3.getRow()).thenReturn(0);
        when(rs3.isAfterLast()).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter3);
            return false;
        });
        iter3.advance(2);
        assertFalse(iter3.hasNext());

        // 4. Direct skip(rs, 2) where getRow() returns -1 (currentRow < 0 fallback).
        final ResultSet rs4 = mock(ResultSet.class);
        when(rs4.getRow()).thenReturn(-1);
        when(rs4.next()).thenReturn(true, true, false);
        assertEquals(2L, JdbcUtil.skip(rs4, 2));

        // 5. skipAfterFailedAbsolute: position < 0 AND position == 0 with isAfterLast() closing stream.
        final ResultSet rs5 = mock(ResultSet.class);
        when(rs5.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(rs5.getRow()).thenReturn(1, -1);
        when(rs5.absolute(3)).thenThrow(new SQLException("absolute failed"));
        when(rs5.next()).thenReturn(true, true, false);
        assertEquals(2L, JdbcUtil.skip(rs5, 2));

        final ResultSet rs6 = mock(ResultSet.class);
        final var iter6 = JdbcUtil.iterate(rs6, rs -> rs.getObject(1));
        when(rs6.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(rs6.getRow()).thenReturn(1, 0);
        when(rs6.absolute(3)).thenThrow(new SQLException("absolute failed"));
        when(rs6.isAfterLast()).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter6);
            return false;
        });
        iter6.advance(2);
        assertFalse(iter6.hasNext());

        // 6. advance(2) where skip returns 2 (< rowsToSkip is FALSE) but getRow() after absolute cancels iterator (|| cancelled TRUE).
        final ResultSet rs7 = mock(ResultSet.class);
        final var iter7 = JdbcUtil.iterate(rs7, rs -> rs.getObject(1));
        when(rs7.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(rs7.getRow()).thenReturn(1).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter7);
            return 3;
        });
        when(rs7.absolute(3)).thenReturn(true);
        iter7.advance(2);
        assertFalse(iter7.hasNext());
    }

    @Test
    void rowIteratorCount_stopsWhenNextCancelsOrClosesResource() throws SQLException {
        // 1. rs.next() calls cancelRows(iter) -> hits 4th operand (!cancelled) in count() while loop.
        final ResultSet rs1 = mock(ResultSet.class);
        final var iter1 = JdbcUtil.iterate(rs1, rs -> rs.getObject(1));
        when(rs1.next()).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter1);
            return true;
        });
        assertEquals(0L, iter1.count());

        // 2. rs.next() calls closeResource() -> hits 3rd operand (resultSet != null) in count() while loop.
        final ResultSet rs2 = mock(ResultSet.class);
        final var iter2 = JdbcUtil.iterate(rs2, rs -> rs.getObject(1));
        when(rs2.next()).thenAnswer(inv -> {
            iter2.closeResource();
            return true;
        });
        assertEquals(0L, iter2.count());
    }

    @Test
    void columnStream_coversNullMetadataCancellationInMetadataAndCheckDateType() throws SQLException {
        // 1. findColumn fails and getMetaData returns null -> column not found.
        final ResultSet rs1 = mock(ResultSet.class);
        when(rs1.next()).thenReturn(true, false);
        when(rs1.findColumn("col")).thenThrow(new SQLException("not found"));
        when(rs1.getMetaData()).thenReturn(null);
        try (var stream = JdbcUtil.stream(rs1, "col")) {
            assertThrows(IllegalArgumentException.class, stream::toList);
        }

        // 2. findColumn fails and getMetaData closes the stream while returning non-null metadata (rowsReleased(owner) == true).
        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData md2 = mock(ResultSetMetaData.class);
        final AtomicReference<com.landawn.abacus.util.stream.Stream<Object>> streamRef2 = new AtomicReference<>();
        when(rs2.next()).thenReturn(true, false);
        when(rs2.findColumn("col")).thenThrow(new SQLException("not found"));
        when(rs2.getMetaData()).thenAnswer(inv -> {
            streamRef2.get().close();
            return md2;
        });
        try (var stream = JdbcUtil.stream(rs2, "col")) {
            streamRef2.set(stream);
            final Iterator<Object> it = com.landawn.abacus.util.stream.Stream.iteratorWithoutCloseWarning(stream);
            assertTrue(it.hasNext());
            assertThrows(NoSuchElementException.class, it::next);
        }

        // 3. ColumnIterator cancelled (not closed) inside getObject -> hits requireOpen() if (cancelled) { releaseRows(); }.
        final ResultSet rs3 = mock(ResultSet.class);
        final var stream3 = JdbcUtil.stream(rs3, 1);
        final var iter3 = (com.landawn.abacus.util.stream.ObjIteratorEx<Object>) com.landawn.abacus.util.stream.Stream.iteratorWithoutCloseWarning(stream3);
        when(rs3.next()).thenReturn(true, false);
        when(rs3.getObject(1)).thenAnswer(inv -> {
            JdbcUtil.cancelRows(iter3);
            return "discarded";
        });
        try (stream3) {
            assertTrue(iter3.hasNext());
            assertThrows(NoSuchElementException.class, iter3::next);
        }

        // 4. ColumnIterator with ResultSetProxy (skips checkDateType) and raw Oracle ResultSet (checkDateType == true).
        final ResultSet rawProxyTarget = mock(ResultSet.class);
        when(rawProxyTarget.next()).thenReturn(true, false);
        when(rawProxyTarget.getObject(1)).thenReturn("proxied");
        try (var s = JdbcUtil.stream(ResultSetProxy.wrap(rawProxyTarget), 1)) {
            assertEquals(List.of("proxied"), s.toList());
        }

        final ResultSet oracleRs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        when(oracleRs.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDatabaseProductName()).thenReturn("Oracle");
        when(oracleRs.next()).thenReturn(true, false);
        when(oracleRs.getObject(1)).thenReturn("ora");
        try (var s = JdbcUtil.stream(oracleRs, 1)) {
            assertEquals(List.of("ora"), s.toList());
        }
    }

    @Test
    void queryByPage_handlesCustomNonOwnedExtractorAndNullPage() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("SELECT 1")).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);

        final AtomicInteger calls = new AtomicInteger();
        try (var pages = JdbcUtil.queryByPage(ds, "SELECT 1", 1, (q, prev) -> {
        }, resultSet -> calls.incrementAndGet() == 1 ? "custom-page" : null)) {
            assertEquals(List.of("custom-page"), pages.toList());
        }
    }
}
