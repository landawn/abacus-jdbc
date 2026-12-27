package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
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
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.Stream;

@Tag("2025")
class CallableQueryResultExtractionTest extends TestBase {
    @Test
    void outputParameterSnapshotsRemainIsolatedAcrossCallbackMutationAndReregistration() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false)) {
            query.registerOutParameter(1, Types.INTEGER);
            query.executeThenAccept((stmt, definitions, firstResultSet) -> definitions.clear());

            final List<Jdbc.OutParam> before = query.executeThenApply((stmt, definitions, firstResultSet) -> definitions);
            assertEquals(1, before.size());
            assertEquals(Types.INTEGER, before.get(0).sqlType());

            query.registerOutParameter(1, Types.VARCHAR);
            final List<Jdbc.OutParam> after = query.executeThenApply((stmt, definitions, firstResultSet) -> definitions);
            assertEquals(1, after.size());
            assertEquals(Types.VARCHAR, after.get(0).sqlType());
            assertEquals(Types.INTEGER, before.get(0).sqlType());
            after.clear();
            assertEquals(1, before.size());
        }
    }

    @Test
    void reusedClassExtractorKeepsMetadataSeparateForEveryResultSet() throws Exception {
        final ResultSet first = singleRow("name", "id");
        final ResultSet second = singleRow("amount");
        when(first.getObject(1)).thenReturn("first");
        when(first.getObject(2)).thenReturn(1);
        when(second.getObject(1)).thenReturn(2.5);
        final CallableStatement statement = statement(first, second);

        try (CallableQuery query = new CallableQuery(statement)) {
            final List<List<Object[]>> rows = query.listAllResultSetsAndGetOutParameters(Object[].class)._1;
            assertEquals(2, rows.size());
            assertEquals(1, rows.get(0).size());
            assertEquals(1, rows.get(1).size());
            assertArrayEquals(new Object[] { "first", 1 }, rows.get(0).get(0));
            assertArrayEquals(new Object[] { 2.5 }, rows.get(1).get(0));
        }
        verify(first).close();
        verify(second).close();
    }

    @Test
    void reusedMapperExtractorsApplyFiltersAndLabelsToEachResultSet() throws Exception {
        for (int variant = 0; variant < 4; variant++) {
            final ResultSet first = singleRow("first_label");
            final ResultSet second = singleRow("second_label");
            when(first.getString(1)).thenReturn("first");
            when(second.getString(1)).thenReturn("second");
            final CallableStatement statement = statement(first, second);
            try (CallableQuery query = new CallableQuery(statement)) {
                final List<List<String>> rows;
                if (variant == 0) {
                    rows = query.listAllResultSetsAndGetOutParameters((Jdbc.RowMapper<String>) rs -> rs.getString(1))._1;
                    assertEquals(List.of(List.of("first"), List.of("second")), rows);
                } else if (variant == 1) {
                    rows = query.listAllResultSetsAndGetOutParameters(rs -> rs.getString(1).startsWith("s"), rs -> rs.getString(1))._1;
                    assertEquals(List.of(List.of(), List.of("second")), rows);
                } else if (variant == 2) {
                    rows = query.listAllResultSetsAndGetOutParameters((rs, labels) -> labels.get(0) + ":" + rs.getString(1))._1;
                    assertEquals(List.of(List.of("first_label:first"), List.of("second_label:second")), rows);
                } else {
                    rows = query.listAllResultSetsAndGetOutParameters((rs, labels) -> labels.get(0).equals("second_label"),
                            (rs, labels) -> labels.get(0) + ":" + rs.getString(1))._1;
                    assertEquals(List.of(List.of(), List.of("second_label:second")), rows);
                }
            }
            verify(first).close();
            verify(second).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "query", "statement", "auto-close" })
    void reusableFirstResultSet_noLongerReusable_skipsTrailingDrain(final String reason) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement statement = reusableStatement(rs);
        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);
             ResultSet first = query.executeQuery()) {
            switch (reason) {
                case "query" -> query.close();
                case "statement" -> when(statement.isClosed()).thenReturn(true);
                case "auto-close" -> query.closeAfterExecution(true);
                default -> throw new AssertionError(reason);
            }
        }
        verify(rs).close();
        verify(statement, never()).getMoreResults();
    }

    // A reusable query's first result set closes itself and then drains the trailing results. cstmt.isClosed() was evaluated in the
    // finally block outside the guarded drain, so its failure replaced the close failure of the result set. A failing isClosed()
    // now counts as "not closed": the drain runs, and its failure is suppressed on the close failure.
    @Test
    void reusableFirstResultSetCloseFailureStaysPrimaryOverIsClosedFailure() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement statement = reusableStatement(rs);
        final SQLException closeFailure = new SQLException("result set close failed");
        final SQLException isClosedFailure = new SQLException("isClosed failed");
        final SQLException drainFailure = new SQLException("drain failed");
        doThrow(closeFailure).when(rs).close();
        doThrow(isClosedFailure).when(statement).isClosed();
        doThrow(drainFailure).when(statement).getMoreResults();

        final CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);

        try {
            final ResultSet first = query.executeQuery();
            final SQLException thrown = assertThrows(SQLException.class, first::close);
            assertSame(closeFailure, thrown);
            assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
        } finally {
            doReturn(false).when(statement).isClosed();
            query.close();
        }
    }

    // A failing isClosed() (an older driver or pool proxy) no longer makes the close of the result set fail: the trailing
    // results are drained as for an open statement.
    @Test
    void reusableFirstResultSetIsClosedFailureDrainsWhenCloseSucceeds() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement statement = reusableStatement(rs);
        final SQLException isClosedFailure = new SQLException("isClosed failed");
        doThrow(isClosedFailure).when(statement).isClosed();

        final CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);

        try {
            final ResultSet first = query.executeQuery();
            first.close();
            verify(rs).close();
            verify(statement).getMoreResults();
        } finally {
            doReturn(false).when(statement).isClosed();
            query.close();
        }
    }

    @Test
    void reusableFirstResultSetDrainFailureIsSuppressedAndRestoresInterrupt() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement statement = reusableStatement(rs);
        final SQLException closeFailure = new SQLException("result set close failed");
        final InterruptedException interrupted = new InterruptedException("drain interrupted");
        doThrow(closeFailure).when(rs).close();
        doReturn(false).when(statement).isClosed();

        final CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);

        try {
            final ResultSet first = query.executeQuery();
            doAnswer(inv -> {
                sneakyThrow(interrupted);
                return null;
            }).when(statement).getMoreResults();

            final SQLException thrown = assertThrows(SQLException.class, first::close);
            assertSame(closeFailure, thrown);
            assertTrue(Arrays.asList(thrown.getSuppressed()).contains(interrupted));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            doReturn(false).when(statement).getMoreResults();
            query.close();
        }
    }

    // Drain failure with a successful result-set close is still thrown itself.
    @Test
    void reusableFirstResultSetDrainFailureIsThrownWhenCloseSucceeds() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement statement = reusableStatement(rs);
        final SQLException drainFailure = new SQLException("drain failed");
        doReturn(false).when(statement).isClosed();

        final CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);

        try {
            final ResultSet first = query.executeQuery();
            doThrow(drainFailure).when(statement).getMoreResults();
            assertSame(drainFailure, assertThrows(SQLException.class, first::close));
        } finally {
            doReturn(false).when(statement).getMoreResults();
            query.close();
        }
    }

    private static CallableStatement reusableStatement(final ResultSet rs) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rs);
        when(statement.getUpdateCount()).thenReturn(-1);
        return statement;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    private static CallableStatement statement(final ResultSet first, final ResultSet second) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(first, second);
        when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);
        return statement;
    }

    private static ResultSet singleRow(final String... labels) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        when(rows.next()).thenReturn(true, false);
        return rows;
    }

    // A procedure with `count` result sets (and no update counts): getResultSet() hands them out in order, getMoreResults()
    // (with or without KEEP_CURRENT_RESULT) reports whether another one follows. `advances` counts every getMoreResults call.
    private static CallableStatement procedureWithResultSets(final int count, final java.util.concurrent.atomic.AtomicInteger advances) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet[] results = new ResultSet[count];

        for (int i = 0; i < count; i++) {
            results[i] = singleRow("c" + i);
        }

        final int[] current = { 0 };
        when(statement.execute()).thenReturn(count > 0);
        when(statement.getResultSet()).thenAnswer(inv -> current[0] < count ? results[current[0]] : null);
        final org.mockito.stubbing.Answer<Boolean> advance = inv -> {
            advances.incrementAndGet();
            current[0]++;
            return current[0] < count;
        };
        when(statement.getMoreResults()).thenAnswer(advance);
        when(statement.getMoreResults(org.mockito.ArgumentMatchers.anyInt())).thenAnswer(advance);
        when(statement.getUpdateCount()).thenReturn(-1);
        return statement;
    }

    // query2/query3ResultSetsAndGetOutParameters drain the remaining results before reading the OUT parameters only after reading
    // all the result sets they extract: with fewer, looking for the next one already advanced past every remaining result, and
    // no further getMoreResults() call is made (one call per result set read). Once all were read, the drain advances until no
    // result remains: one call per result set left unread, plus the final one.
    @Test
    void queryNResultSetsSkipTheExtraDrainWithFewerResultSets() throws Exception {
        final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> labels.get(0);

        // {result sets produced, expected getMoreResults calls} for query2ResultSetsAndGetOutParameters
        for (final int[] scenario : new int[][] { { 0, 0 }, { 1, 1 }, { 2, 2 }, { 3, 3 } }) {
            final java.util.concurrent.atomic.AtomicInteger advances = new java.util.concurrent.atomic.AtomicInteger();
            final CallableStatement statement = procedureWithResultSets(scenario[0], advances);

            try (CallableQuery query = new CallableQuery(statement)) {
                final com.landawn.abacus.util.Tuple.Tuple3<String, String, Jdbc.OutParamResult> result = query.query2ResultSetsAndGetOutParameters(extractor,
                        extractor);
                assertEquals(scenario[0] > 0 ? "c0" : null, result._1);
                assertEquals(scenario[0] > 1 ? "c1" : null, result._2);
            }

            assertEquals(scenario[1], advances.get(), "query2 with " + scenario[0] + " result sets");
        }

        // {result sets produced, expected getMoreResults calls} for query3ResultSetsAndGetOutParameters
        for (final int[] scenario : new int[][] { { 0, 0 }, { 1, 1 }, { 2, 2 }, { 3, 3 }, { 4, 4 } }) {
            final java.util.concurrent.atomic.AtomicInteger advances = new java.util.concurrent.atomic.AtomicInteger();
            final CallableStatement statement = procedureWithResultSets(scenario[0], advances);

            try (CallableQuery query = new CallableQuery(statement)) {
                final com.landawn.abacus.util.Tuple.Tuple4<String, String, String, Jdbc.OutParamResult> result = query
                        .query3ResultSetsAndGetOutParameters(extractor, extractor, extractor);
                assertEquals(scenario[0] > 0 ? "c0" : null, result._1);
                assertEquals(scenario[0] > 1 ? "c1" : null, result._2);
                assertEquals(scenario[0] > 2 ? "c2" : null, result._3);
            }

            assertEquals(scenario[1], advances.get(), "query3 with " + scenario[0] + " result sets");
        }
    }

    // ============================================================================
    // Result draining and recovery on advance/lookup/close failures
    // ============================================================================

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
    @CsvSource({ "query, false", "query, true", "stream, false", "stream, true", "all, false", "all, true", "streamAll, false", "streamAll, true" })
    void aFailedAdvanceMustNotReadAnAlreadyConsumedCountOrSkipFollowingRows(final String operation, final boolean nullCursor) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("advance");
        when(stmt.execute()).thenReturn(nullCursor);
        if (nullCursor) {
            when(stmt.getResultSet()).thenReturn(null, rows);
        } else {
            when(stmt.getResultSet()).thenReturn(rows);
        }
        // Only one successful count lookup per result is legal. The next -1 belongs to the end marker.
        when(stmt.getUpdateCount()).thenReturn(nullCursor ? -1 : 2, -1);
        when(stmt.getMoreResults()).thenThrow(failure).thenReturn(true, false);
        when(rows.next()).thenReturn(true, false);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertLookupFailed(query, operation, failure);
            verify(stmt, times(3)).getMoreResults();
            verify(stmt, times(nullCursor ? 1 : 2)).getUpdateCount();
            verify(stmt, times(nullCursor ? 2 : 1)).getResultSet();
            verify(rows, times(2)).next();
            verify(rows).close();
            assertEquals(List.of(), List.of(failure.getSuppressed()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aBufferedFirstAdvanceFailureOnlyRetriesForReuse(final boolean reusable) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("advance");
        final SQLException cleanup = new SQLException("discard");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(1);
        when(stmt.getMoreResults()).thenThrow(failure, cleanup);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(!reusable)) {
            assertLookupFailed(query, "query", failure);
            verify(stmt, times(reusable ? 2 : 1)).getMoreResults();
            verify(stmt).getUpdateCount();
            assertEquals(reusable ? List.of(cleanup) : List.of(), List.of(failure.getSuppressed()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "query", "stream", "out", "execute", "all" })
    void failedUpdateCountLookupStillReleasesFollowingStreamingResults(final String operation) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("count unavailable");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(1, -1);
        when(stmt.getMoreResults()).thenReturn(true, false);
        when(stmt.getResultSet()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution("execute".equals(operation))) {
            assertLookupFailed(query, operation, failure);
            verify(stmt).getResultSet();
            verify(rows, times(2)).next();
            verify(rows).close();
            verify(stmt, times(2)).getMoreResults();
            verify(stmt).getFetchSize();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "query", "stream", "out", "all", "streamAll" })
    void autoClosingBufferedCallDoesNotRetryAFailedCount(final String operation) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("count unavailable");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenThrow(failure, new SQLException("unnecessary retry"));
        try (CallableQuery query = new CallableQuery(stmt)) {
            assertLookupFailed(query, operation, failure);
            verify(stmt).getUpdateCount();
            verify(stmt, never()).getMoreResults();
            verify(stmt).close();
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aCountLookupThatClosesTheStatementIsNeverRetried(final boolean afterRows) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("connection lost");
        final AtomicBoolean closed = new AtomicBoolean();
        when(stmt.execute()).thenReturn(afterRows);
        when(stmt.getResultSet()).thenReturn(rows);
        when(stmt.isClosed()).thenAnswer(invocation -> closed.get());
        when(stmt.getUpdateCount()).thenAnswer(invocation -> {
            closed.set(true);
            throw failure;
        });

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertSame(failure, assertThrows(SQLException.class, query::executeAndGetOutParameters));
            verify(stmt).getUpdateCount();
            verify(stmt, times(afterRows ? 1 : 0)).getMoreResults();
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aFailedCountLookupMustNotAdvancePastAnEndMarker(final boolean streaming) throws SQLException {
        final CallableStatement stmt = streaming ? streamingStatement() : mock(CallableStatement.class);
        final SQLException failure = new SQLException("count unavailable");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertSame(failure, assertThrows(SQLException.class, query::executeAndGetOutParameters));
            verify(stmt, times(2)).getUpdateCount();
            verify(stmt, never()).getMoreResults();
            verify(stmt, never()).getResultSet();
        }
    }

    @Test
    void closingAnUntraversedBufferedCallChecksTheFirstCountBeforeAdvancing() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            query.closeAllResultsAndQueryIfAllowed(query.executeForResultSets(), null);
            verify(stmt).getUpdateCount();
            verify(stmt, never()).getMoreResults();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { -1, 0 })
    void anInitialBufferedCountFailureDuringCleanupDoesNotRepeatDriverDetection(final int count) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("initial count unavailable");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(count, -1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            final var iter = query.executeForResultSets();
            assertSame(failure, assertThrows(SQLException.class, () -> query.closeAllResultsAndQueryIfAllowed(iter, null)));
            verify(stmt).getFetchSize();
            verify(stmt, times(count == -1 ? 2 : 3)).getUpdateCount();
            verify(stmt, times(count == -1 ? 0 : 1)).getMoreResults();
        }
    }

    @ParameterizedTest
    @CsvSource({ "all, false", "all, true", "streamAll, false", "streamAll, true" })
    void failedBufferedCountLookupChecksForTheEndBeforeAdvancing(final String operation, final boolean afterRows) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("count unavailable");
        when(stmt.execute()).thenReturn(afterRows);
        when(stmt.getResultSet()).thenReturn(rows);
        when(rows.isClosed()).thenReturn(true); // The extractor has already closed this result when the iterator advances.
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertLookupFailed(query, operation, failure);
            verify(stmt, times(2)).getUpdateCount();
            verify(stmt, times(afterRows ? 1 : 0)).getMoreResults();
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retryOfAFailedBufferedCountMustSucceedBeforeAdvancing(final boolean retrySucceeds) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException first = new SQLException("count unavailable");
        final SQLException second = new SQLException("count still unavailable");
        when(stmt.execute()).thenReturn(false);
        if (retrySucceeds) {
            when(stmt.getUpdateCount()).thenThrow(first).thenReturn(0, -1);
        } else {
            when(stmt.getUpdateCount()).thenThrow(first, second);
        }
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertLookupFailed(query, "all", first);
            verify(stmt, times(retrySucceeds ? 3 : 2)).getUpdateCount();
            verify(stmt, times(retrySucceeds ? 1 : 0)).getMoreResults();
            assertEquals(retrySucceeds ? List.of() : List.of(second), List.of(first.getSuppressed()));
        }
    }

    @ParameterizedTest
    @CsvSource({ "out, false", "out, true", "execute, false", "execute, true" })
    void drainRecoversAnUnclaimedStreamingCursorAfterAnotherResult(final String operation, final boolean startsWithRows) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet first = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        final SQLException failure = new SQLException("cursor unavailable");
        when(stmt.execute()).thenReturn(startsWithRows);
        when(stmt.getUpdateCount()).thenReturn(startsWithRows ? -1 : 1, -1);
        when(stmt.getMoreResults()).thenReturn(true, false);
        if (startsWithRows) {
            when(stmt.getResultSet()).thenReturn(first).thenThrow(failure).thenReturn(last);
        } else {
            when(stmt.getResultSet()).thenThrow(failure).thenReturn(last);
        }
        when(last.next()).thenReturn(true, false);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution("execute".equals(operation))) {
            assertLookupFailed(query, operation, failure);
            verify(stmt, times(startsWithRows ? 3 : 2)).getResultSet();
            verify(stmt, times(2)).getMoreResults();
            verify(stmt).getFetchSize();
            verify(first, never()).close();
            verify(last, times(2)).next();
            verify(last).close();
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "query", "stream", "out", "execute", "all" })
    void failedFirstCursorLookupDoesNotStrandStreamingResults(final String operation) throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("cursor unavailable");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution("execute".equals(operation))) {
            assertLookupFailed(query, operation, failure);
            // Only a failed lookup can be attempted again. A returned cursor must be consumed once.
            verify(stmt, times(2)).getResultSet();
            verify(rows, times(2)).next();
            verify(rows).close();
            verify(stmt).getMoreResults();
            verify(stmt, times("execute".equals(operation) ? 1 : 0)).close();
        }
    }

    @Test
    void aCallReportingRowsAdvancesPastANullCursorOnRetry() throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("cursor lookup");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(null, rows);
        when(stmt.getMoreResults()).thenReturn(true, false);
        // execute() reported rows. A null cursor on retry doesn't make this the end of the procedure.
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(stmt)) {
            assertLookupFailed(query, "streamAll", failure);
        }
        verify(rows).next();
        verify(rows).close();
        verify(stmt).getUpdateCount();
    }

    private static void assertLookupFailed(final CallableQuery query, final String operation, final SQLException failure) {
        if ("streamAll".equals(operation)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> query.streamAllResultSets(rs -> 1).toList()).getCause());
            return;
        }
        if ("stream".equals(operation)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> query.stream(row -> 1).toList()).getCause());
            return;
        }
        assertSame(failure, assertThrows(SQLException.class, () -> {
            switch (operation) {
                case "query" -> query.exists();
                case "out" -> query.executeAndGetOutParameters();
                case "execute" -> query.execute();
                case "all" -> query.queryAllResultSets(row -> 1);
                default -> throw new AssertionError(operation);
            }
        }));
    }

    @Test
    void aStreamClosedDuringALookupDrainsTheReturnedCursorBeforeAdvancing() throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false);
             var results = query.streamAllResultSets(row -> row.getInt(1))) {
            when(stmt.getResultSet()).thenAnswer(invocation -> {
                results.close();
                return rows;
            }).thenThrow(new SQLException("looked up a cursor twice"));
            final var iterator = Stream.iteratorWithoutCloseWarning(results);
            assertFalse(iterator.hasNext());
            verify(stmt).getResultSet();
            verify(rows, times(2)).next();
            verify(rows).close();
            verify(stmt).getMoreResults();
            verify(rows, never()).getInt(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aFailedBufferedLookupAdvancesOnlyAReusableStatement(final boolean reusable) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("cursor unavailable");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(failure);
        when(stmt.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(!reusable)) {
            assertSame(failure, assertThrows(SQLException.class, query::exists));
            verify(stmt).getResultSet();
            verify(stmt, times(reusable ? 1 : 0)).getMoreResults();
            verify(stmt, times(reusable ? 0 : 1)).close();
        }
    }

    @Test
    void cleanupRetainsTheStreamingDecisionAfterALookupFailure() throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("cursor unavailable");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE).thenThrow(new SQLException("already probed"));
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertSame(failure, assertThrows(SQLException.class, query::executeAndGetOutParameters));
            verify(stmt).getFetchSize();
            verify(rows, times(2)).next();
            verify(rows).close();
        }
    }

    @Test
    void failureDrainingAnUndeliveredResultIsSuppressedOnTheLookupError() throws SQLException {
        final CallableStatement stmt = streamingStatement();
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("cursor unavailable");
        final SQLException second = new SQLException("drain");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(rows);
        when(rows.next()).thenThrow(second);
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            assertSame(failure, assertThrows(SQLException.class, query::exists));
            assertEquals(List.of(second), List.of(failure.getSuppressed()));
            verify(rows).close();
            verify(stmt, never()).getMoreResults();
        }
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
    void nonStreamingDrainFailure_doesNotDrainTwice() throws SQLException {
        // 1) queryAndGetOutParameters(ResultExtractor)
        assertSingleDrainAttempt(1, cq -> cq.queryAndGetOutParameters(rs -> rs.next()));

        // 2) queryAndGetOutParameters(BiResultExtractor)
        assertSingleDrainAttempt(1, cq -> cq.queryAndGetOutParameters((rs, labels) -> rs.next()));

        // 3) listAndGetOutParameters(RowMapper)
        assertSingleDrainAttempt(1, cq -> cq.listAndGetOutParameters(rs -> rs.getInt(1)));

        // 4) query2ResultSetsAndGetOutParameters
        assertSingleDrainAttempt(2, cq -> cq.query2ResultSetsAndGetOutParameters((rs, labels) -> rs.next(), (rs, labels) -> rs.next()));

        // 5) query3ResultSetsAndGetOutParameters
        assertSingleDrainAttempt(3,
                cq -> cq.query3ResultSetsAndGetOutParameters((rs, labels) -> rs.next(), (rs, labels) -> rs.next(), (rs, labels) -> rs.next()));
    }

    @FunctionalInterface
    private interface CallableAction {
        void run(CallableQuery cq) throws SQLException;
    }

    private static void assertSingleDrainAttempt(final int resultSetCount, final CallableAction action) throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final ResultSet[] resultSets = new ResultSet[resultSetCount];
        for (int i = 0; i < resultSetCount; i++) {
            resultSets[i] = mockSingleIntResultSet(i + 1);
        }

        final SQLException firstDrainFailure = new SQLException("drain failure 1");
        final SQLException secondDrainFailure = new SQLException("unexpected second drain");
        final AtomicInteger getMoreCalls = new AtomicInteger();

        when(cs.execute()).thenReturn(true);
        if (resultSetCount == 1) {
            when(cs.getResultSet()).thenReturn(resultSets[0]);
        } else if (resultSetCount == 2) {
            when(cs.getResultSet()).thenReturn(resultSets[0], resultSets[1]);
        } else {
            when(cs.getResultSet()).thenReturn(resultSets[0], resultSets[1], resultSets[2]);
        }
        when(cs.getMoreResults()).thenAnswer(inv -> {
            final int call = getMoreCalls.incrementAndGet();
            if (call < resultSetCount) {
                return true;
            }
            if (call == resultSetCount) {
                throw firstDrainFailure;
            }
            throw secondDrainFailure;
        });
        when(cs.getUpdateCount()).thenReturn(-1);

        final CallableQuery cq = new CallableQuery(cs).closeAfterExecution(false);
        final SQLException thrown = assertThrows(SQLException.class, () -> action.run(cq));

        assertSame(firstDrainFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length, "drain must not run a second time in finally");
        verify(cs, times(resultSetCount)).getMoreResults();
        assertFalse(cq.isClosed);

        cq.close();
    }

    private static ResultSet mockSingleIntResultSet(final int value) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt(1)).thenReturn(value);
        return rs;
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
