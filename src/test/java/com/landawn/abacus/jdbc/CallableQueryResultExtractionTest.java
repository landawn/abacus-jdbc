package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
class CallableQueryResultExtractionTest {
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

    @Test
    void emptyResultSet_columnAccessFailsButTheCursorRemainsUsable() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(statement)) {
            final String message = query.query(rs -> {
                final SQLException failure = assertThrows(SQLException.class, () -> rs.getString(1));
                assertFalse(rs.equals(null));
                assertFalse(rs.next());
                assertSame(statement, rs.getStatement());
                return failure.getMessage();
            });
            assertEquals("The stored procedure did not return a ResultSet", message);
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

    @Test
    void emptyResultSet_unwrapAndIsWrapperFor_handleNullAndValidClassesPerJdbcContract() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false)) {
            final ResultSetMetaData firstMeta = query.query(rs -> {
                assertFalse(rs.isWrapperFor(null));
                assertThrows(SQLException.class, () -> rs.unwrap(null));
                assertEquals(rs, rs.unwrap(ResultSet.class));
                final ResultSetMetaData meta = rs.getMetaData();
                assertFalse(meta.isWrapperFor(null));
                assertThrows(SQLException.class, () -> meta.unwrap(null));
                assertSame(meta, meta.unwrap(ResultSetMetaData.class));
                return meta;
            });

            final ResultSetMetaData secondMeta = query.query(ResultSet::getMetaData);
            assertSame(firstMeta, secondMeta);
        }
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

    // registerOutParameter(String, ...) rejects a null or empty name before calling the driver, closing the query.
    @Test
    void registerOutParameterByNameRejectsEmptyNameAndCloses() throws Exception {
        for (int overload = 0; overload < 6; overload++) {
            for (final String name : new String[] { "", "   ", null }) {
                final CallableStatement statement = mock(CallableStatement.class);
                final CallableQuery query = new CallableQuery(statement);
                final int o = overload;

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                    switch (o) {
                        case 0 -> query.registerOutParameter(name, Types.INTEGER);
                        case 1 -> query.registerOutParameter(name, Types.DECIMAL, 2);
                        case 2 -> query.registerOutParameter(name, Types.STRUCT, "ADDRESS_T");
                        case 3 -> query.registerOutParameter(name, java.sql.JDBCType.INTEGER);
                        case 4 -> query.registerOutParameter(name, java.sql.JDBCType.DECIMAL, 2);
                        default -> query.registerOutParameter(name, java.sql.JDBCType.STRUCT, "ADDRESS_T");
                    }
                });

                assertTrue(thrown.getMessage().contains("'parameterName' can't be null or blank"), thrown.getMessage());
                assertTrue(query.isClosed, "overload " + overload);
                verify(statement).close();
                assertTrue(org.mockito.Mockito.mockingDetails(statement)
                        .getInvocations()
                        .stream()
                        .noneMatch(i -> i.getMethod().getName().equals("registerOutParameter")), "overload " + overload);
            }
        }
    }
}
