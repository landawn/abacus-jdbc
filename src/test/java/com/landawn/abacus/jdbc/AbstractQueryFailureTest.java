package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Throwables;

class AbstractQueryFailureTest extends AbstractQueryTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "exists", "forEach", "labels", "insert", "insertLabels", "batch", "batchLabels", "update", "batchUpdate" })
    void repeatedCursorFailureDoesNotMaskTheReadOrPreventQueryCleanup(final String operation) throws SQLException {
        final ResultSet rows = Mockito.mock(ResultSet.class);
        final SQLException failure = new SQLException("closed connection");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        when(preparedStatement.executeQuery()).thenReturn(rows);
        when(preparedStatement.getGeneratedKeys()).thenReturn(rows);
        when(rows.next()).thenThrow(failure);
        doThrow(failure).when(rows).close();
        query.onClose(() -> {
            throw cleanup;
        });

        assertSame(failure, assertThrows(SQLException.class, () -> {
            switch (operation) {
                case "exists" -> query.exists();
                case "forEach" -> query.forEach(row -> {
                });
                case "labels" -> query.list((row, labels) -> row.getInt(1));
                case "insert" -> query.insert();
                case "insertLabels" -> query.insert((row, labels) -> row.getInt(1));
                case "batch" -> query.batchInsert();
                case "batchLabels" -> query.batchInsert((row, labels) -> row.getInt(1));
                case "update" -> query.updateAndReturnGeneratedKeys(row -> row.getInt(1));
                case "batchUpdate" -> query.batchUpdateAndReturnGeneratedKeys((row, labels) -> row.getInt(1));
                default -> throw new AssertionError(operation);
            }
        }));
        assertArrayEquals(new Throwable[] { cleanup }, failure.getSuppressed());
        verify(rows).close();
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cursorCloseFailureRetainsOwnershipAndInterruptStatus(final boolean readFails) throws SQLException {
        final ResultSet rows = Mockito.mock(ResultSet.class);
        final SQLException primary = new SQLException("read");
        final InterruptedException interrupted = new InterruptedException("close");
        when(preparedStatement.executeQuery()).thenReturn(rows);
        if (readFails) {
            when(rows.next()).thenThrow(primary);
        }
        Mockito.doAnswer(invocation -> {
            throw interrupted;
        }).when(rows).close();
        try (TestQuery reusable = query.closeAfterExecution(false)) {
            assertSame(readFails ? primary : interrupted, assertThrows(Throwable.class, reusable::queryForInt));
            assertEquals(readFails, Thread.currentThread().isInterrupted());
            if (readFails) {
                assertArrayEquals(new Throwable[] { interrupted }, primary.getSuppressed());
            }
            verify(preparedStatement, never()).close();
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest(name = "{0}, {2}, autoClose={3}")
    @MethodSource("executionFailures")
    void execute_driverFailure_preservesFailureAndHonorsResourceOwnership(final String operationName,
            final Throwables.Consumer<TestQuery, SQLException> operation, final FailureKind kind, final boolean autoClose) throws SQLException {
        final Throwable primary = kind.create();
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        doThrow(primary).when(preparedStatement).executeQuery();
        doThrow(primary).when(preparedStatement).execute();
        doThrow(primary).when(preparedStatement).executeUpdate();
        doThrow(primary).when(preparedStatement).executeLargeUpdate();
        doThrow(primary).when(preparedStatement).executeBatch();
        doThrow(primary).when(preparedStatement).executeLargeBatch();
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(autoClose).onClose(() -> {
            throw cleanup;
        });

        assertSame(primary, assertThrows(primary.getClass(), () -> operation.accept(query)));
        assertEquals(autoClose, query.isClosed);
        assertArrayEquals(autoClose ? new Throwable[] { cleanup } : new Throwable[0], primary.getSuppressed());
        if (autoClose) {
            verify(preparedStatement).close();
        } else {
            verify(preparedStatement, never()).close();
            assertSame(cleanup, assertThrows(IllegalStateException.class, query::close));
        }
    }

    // A driver, extractor or mapper can throw an undeclared checked exception (Kotlin, sneaky throw). The multiple-result
    // methods took it for success, so the failing drain (closeAfterExecution(false)) or close handler replaced it.
    @ParameterizedTest(name = "{0}, autoClose={2}")
    @MethodSource("multipleResultOperations")
    void multipleResults_undeclaredCheckedReadFailure_staysPrimaryOverCleanupFailures(final String operationName,
            final Throwables.Consumer<TestQuery, SQLException> operation, final boolean autoClose) throws SQLException {
        final IOException readFailure = new IOException("reading the result set failed");
        final SQLException drainFailure = new SQLException("drain failed");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("c");
        when(rs.next()).thenAnswer(invocation -> {
            throw readFailure;
        });
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getMoreResults()).thenThrow(drainFailure);
        query.closeAfterExecution(autoClose).onClose(() -> {
            throw cleanup;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> operation.accept(query));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { autoClose ? cleanup : drainFailure }, thrown.getSuppressed());
        assertEquals(autoClose, query.isClosed);
        verify(rs).close();

        if (!autoClose) {
            assertSame(cleanup, assertThrows(IllegalStateException.class, query::close));
        }
    }

    // BUG FIX: the drain of a statement kept open (closeAfterExecution(false)) and the result cleanup caught only SQL/runtime
    // exceptions and errors: an undeclared checked drain failure escaped and replaced the read failure, also undeclared.
    @ParameterizedTest(name = "{0}")
    @MethodSource("multipleResultOperationsKeepingTheStatement")
    void multipleResults_undeclaredCheckedDrainFailure_isSuppressedOnTheReadFailure(final String operationName,
            final Throwables.Consumer<TestQuery, SQLException> operation, final boolean autoClose) throws SQLException {
        final IOException readFailure = new IOException("reading the result set failed");
        final IOException drainFailure = new IOException("drain failed, undeclared");
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("c");
        when(rs.next()).thenAnswer(invocation -> {
            throw readFailure;
        });
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getMoreResults()).thenAnswer(invocation -> {
            throw drainFailure;
        });
        query.closeAfterExecution(autoClose);

        final Throwable thrown = assertThrows(Throwable.class, () -> operation.accept(query));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
        verify(rs).close();
    }

    private static Stream<Arguments> multipleResultOperationsKeepingTheStatement() {
        return multipleResultOperations().filter(arguments -> !(Boolean) arguments.get()[2]);
    }

    private static Stream<Arguments> multipleResultOperations() {
        return Stream
                .of(operation("query2ResultSets", q -> q.query2ResultSets((rs, labels) -> rs.next(), (rs, labels) -> rs.next())),
                        operation("query3ResultSets", q -> q.query3ResultSets((rs, labels) -> rs.next(), (rs, labels) -> rs.next(), (rs, labels) -> rs.next())),
                        operation("queryAllResultSets(resultExtractor)", q -> q.queryAllResultSets(rs -> rs.next())),
                        operation("queryAllResultSets(biResultExtractor)", q -> q.queryAllResultSets((rs, labels) -> rs.next())),
                        operation("listAllResultSets(class)", q -> q.listAllResultSets(String.class)),
                        operation("listAllResultSets(rowMapper)", q -> q.listAllResultSets(rs -> rs.getString(1))),
                        operation("listAllResultSets(rowFilter,rowMapper)", q -> q.listAllResultSets(rs -> true, rs -> rs.getString(1))),
                        operation("listAllResultSets(biRowMapper)", q -> q.listAllResultSets((rs, labels) -> rs.getString(1))),
                        operation("listAllResultSets(biRowFilter,biRowMapper)",
                                q -> q.listAllResultSets((rs, labels) -> true, (rs, labels) -> rs.getString(1))))
                .flatMap(test -> Stream.of(false, true).map(autoClose -> Arguments.of(test.name(), test.operation(), autoClose)));
    }

    private static Stream<Arguments> executionFailures() {
        return Stream.concat(operations().flatMap(test -> failures(test, Stream.of(FailureKind.values()))),
                Stream.of(operation("stream(rowMapper)", q -> q.stream(rs -> rs.getString(1)).toList()),
                        operation("streamAllResultSets", q -> q.streamAllResultSets((Jdbc.ResultExtractor<Integer>) rs -> 1).toList()))
                        .flatMap(test -> failures(test, Stream.of(FailureKind.RUNTIME, FailureKind.ERROR))));
    }

    private static Stream<Arguments> failures(final QueryOperation test, final Stream<FailureKind> kinds) {
        return kinds.flatMap(kind -> Stream.of(false, true).map(autoClose -> Arguments.of(test.name(), test.operation(), kind, autoClose)));
    }

    private static Stream<QueryOperation> operations() {
        return Stream.of(operation("queryForBoolean", TestQuery::queryForBoolean), operation("queryForChar", TestQuery::queryForChar),
                operation("queryForByte", TestQuery::queryForByte), operation("queryForShort", TestQuery::queryForShort),
                operation("queryForInt", TestQuery::queryForInt), operation("queryForLong", TestQuery::queryForLong),
                operation("queryForFloat", TestQuery::queryForFloat), operation("queryForDouble", TestQuery::queryForDouble),
                operation("queryForString", TestQuery::queryForString), operation("queryForBigInteger", TestQuery::queryForBigInteger),
                operation("queryForBigDecimal", TestQuery::queryForBigDecimal), operation("queryForDate", TestQuery::queryForDate),
                operation("queryForTime", TestQuery::queryForTime), operation("queryForTimestamp", TestQuery::queryForTimestamp),
                operation("queryForBytes", TestQuery::queryForBytes), operation("queryForSingleValue(type)", q -> q.queryForSingleValue(Type.of(String.class))),
                operation("queryForSingleNonNull(type)", q -> q.queryForSingleNonNull(Type.of(String.class))),
                operation("query3ResultSets", q -> q.query3ResultSets((rs, labels) -> 1, (rs, labels) -> 2, (rs, labels) -> 3)),
                operation("queryAllResultSets", q -> q.queryAllResultSets((rs, labels) -> 1)),
                operation("findFirstOrNull(class)", q -> q.findFirstOrNull(String.class)),
                operation("findFirstOrNull(rowMapper)", q -> q.findFirstOrNull(rs -> rs.getString(1))),
                operation("findFirstOrNull(rowFilter,rowMapper)", q -> q.findFirstOrNull(rs -> true, rs -> rs.getString(1))),
                operation("findFirstOrNull(biRowMapper)", q -> q.findFirstOrNull((rs, labels) -> rs.getString(1))),
                operation("findFirstOrNull(biRowFilter,biRowMapper)", q -> q.findFirstOrNull((rs, labels) -> true, (rs, labels) -> rs.getString(1))),
                operation("list(rowFilter,rowMapper,max)", q -> q.list(rs -> true, rs -> rs.getString(1), 10)),
                operation("list(biRowFilter,biRowMapper,max)", q -> q.list((rs, labels) -> true, (rs, labels) -> rs.getString(1), 10)),
                operation("listAllResultSets(class)", q -> q.listAllResultSets(String.class)),
                operation("listAllResultSets(rowMapper)", q -> q.listAllResultSets(rs -> rs.getString(1))),
                operation("listAllResultSets(rowFilter,rowMapper)", q -> q.listAllResultSets(rs -> true, rs -> rs.getString(1))),
                operation("listAllResultSets(biRowMapper)", q -> q.listAllResultSets((rs, labels) -> rs.getString(1))),
                operation("listAllResultSets(biRowFilter,biRowMapper)", q -> q.listAllResultSets((rs, labels) -> true, (rs, labels) -> rs.getString(1))),
                operation("exists", TestQuery::exists), operation("ifExists(rowConsumer)", q -> q.ifExists(rs -> rs.getString(1))),
                operation("ifExists(biRowConsumer)", q -> q.ifExists((rs, labels) -> rs.getString(1))),
                operation("ifExistsOrElse(rowConsumer)", q -> q.ifExistsOrElse(rs -> rs.getString(1), () -> {
                })), operation("ifExistsOrElse(biRowConsumer)", q -> q.ifExistsOrElse((rs, labels) -> rs.getString(1), () -> {
                })), operation("count", TestQuery::count), operation("count(rowFilter)", q -> q.count(rs -> true)),
                operation("count(biRowFilter)", q -> q.count((rs, labels) -> true)), operation("anyMatch(rowFilter)", q -> q.anyMatch(rs -> true)),
                operation("anyMatch(biRowFilter)", q -> q.anyMatch((rs, labels) -> true)), operation("allMatch(rowFilter)", q -> q.allMatch(rs -> true)),
                operation("allMatch(biRowFilter)", q -> q.allMatch((rs, labels) -> true)),
                operation("forEach(rowConsumer)", q -> q.forEach(rs -> rs.getString(1))),
                operation("forEach(rowFilter,rowConsumer)", q -> q.forEach(rs -> true, rs -> rs.getString(1))),
                operation("forEach(biRowConsumer)", q -> q.forEach((rs, labels) -> rs.getString(1))),
                operation("forEach(biRowFilter,biRowConsumer)", q -> q.forEach((rs, labels) -> true, (rs, labels) -> rs.getString(1))),
                operation("insert(rowMapper)", q -> q.insert(rs -> rs.getLong(1))),
                operation("insert(biRowMapper)", q -> q.insert((rs, labels) -> rs.getLong(1))),
                operation("batchInsert(rowMapper)", q -> q.batchInsert(rs -> rs.getLong(1))), operation("update", TestQuery::update),
                operation("updateAndReturnGeneratedKeys(rowMapper)", q -> q.updateAndReturnGeneratedKeys(rs -> rs.getLong(1))),
                operation("updateAndReturnGeneratedKeys(biRowMapper)", q -> q.updateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))),
                operation("batchUpdateAndReturnGeneratedKeys(rowMapper)", q -> q.batchUpdateAndReturnGeneratedKeys(rs -> rs.getLong(1))),
                operation("batchUpdateAndReturnGeneratedKeys(biRowMapper)", q -> q.batchUpdateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))),
                operation("largeUpdate", TestQuery::largeUpdate), operation("largeBatchUpdate", TestQuery::largeBatchUpdate),
                operation("execute", TestQuery::execute), operation("executeThenApply(function)", q -> q.executeThenApply(stmt -> 1)),
                operation("executeThenApply(biFunction)", q -> q.executeThenApply((stmt, result) -> 1)),
                operation("executeThenAccept(consumer)", q -> q.executeThenAccept(stmt -> stmt.getUpdateCount())),
                operation("executeThenAccept(biConsumer)", q -> q.executeThenAccept((stmt, result) -> stmt.getUpdateCount())));
    }

    private static QueryOperation operation(final String name, final Throwables.Consumer<TestQuery, SQLException> operation) {
        return new QueryOperation(name, operation);
    }

    private record QueryOperation(String name, Throwables.Consumer<TestQuery, SQLException> operation) {
    }

    private enum FailureKind {
        SQL, RUNTIME, ERROR;

        Throwable create() {
            return switch (this) {
                case SQL -> new SQLException("driver execution failed");
                case RUNTIME -> new IllegalStateException("driver execution failed");
                case ERROR -> new AssertionError("driver execution failed");
            };
        }
    }

    @Nested
    class LogFailure {
        private final AtomicInteger failures = new AtomicInteger();

        @Test
        void failedCloseDiagnosticPreservesExecutionFailureAndSuppressedCloseFailure() throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final SQLException executionFailure = new SQLException("update");
            final RuntimeException closeFailure = new IllegalStateException("close");
            when(statement.executeUpdate()).thenThrow(executionFailure);
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw closeFailure;
            });

            withLoggerFailingOn(AbstractQuery.class, "Failed to close Query", failures,
                    () -> assertSame(executionFailure, assertThrows(SQLException.class, pq::update)));

            assertEquals(1, failures.get());
            assertArrayEquals(new Throwable[] { closeFailure }, executionFailure.getSuppressed());
            verify(statement).close();
        }

        @Test
        void failedResetDiagnosticStillRestoresRemainingPropertiesAndClosesStatement() throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            when(statement.getFetchSize()).thenReturn(10);
            when(statement.getQueryTimeout()).thenReturn(30);
            doThrow(new SQLException("reset")).when(statement).setFetchSize(10);
            final PreparedQuery pq = new PreparedQuery(statement).setFetchSize(50).setQueryTimeout(60);

            withLoggerFailingOn(AbstractQuery.class, "Failed to reset fetch size", failures, pq::close);

            assertEquals(1, failures.get());
            verify(statement).setQueryTimeout(30);
            verify(statement).close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void update_closeAndDiagnosticFail_preservesTheExecutionFailureUnlessTheVmFails(final boolean fatal) throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final SQLException execution = new SQLException("update");
            final IllegalStateException close = new IllegalStateException("close");
            final Error diagnostic = fatal ? new InternalError("appender") : new AssertionError("appender");
            when(statement.executeUpdate()).thenThrow(execution);
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw close;
            });

            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to close Query", failures, () -> diagnostic,
                    () -> assertSame(fatal ? diagnostic : execution, assertThrows(Throwable.class, pq::update)));

            assertEquals(1, failures.get());
            assertArrayEquals(fatal ? new Throwable[] { close } : new Throwable[] { close, diagnostic }, execution.getSuppressed());
            assertArrayEquals(fatal ? new Throwable[] { execution } : new Throwable[0], diagnostic.getSuppressed());
            verify(statement).close();
        }

        @Test
        void update_fatalCloseFollowedByFatalDiagnostic_keepsTheFirstVmError() throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final SQLException execution = new SQLException("update");
            final InternalError close = new InternalError("close");
            final StackOverflowError diagnostic = new StackOverflowError("appender");
            when(statement.executeUpdate()).thenThrow(execution);
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw close;
            });

            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to close Query", failures, () -> diagnostic,
                    () -> assertSame(close, assertThrows(InternalError.class, pq::update)));

            assertEquals(1, failures.get());
            assertArrayEquals(new Throwable[] { execution, diagnostic }, close.getSuppressed());
            verify(statement).close();
        }

        @Test
        void close_clearParametersWarningAndCloseFail_preservesTheDiagnosticAndBothDriverFailures() throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final SQLException clear = new SQLException("clear parameters");
            final AssertionError diagnostic = new AssertionError("appender");
            final AssertionError close = new AssertionError("close");
            doThrow(clear).when(statement).clearParameters();
            doThrow(close).when(statement).close();
            final CallableQuery cq = new CallableQuery(statement);

            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to clear parameters", failures, () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, cq::close)));

            assertEquals(1, failures.get());
            assertArrayEquals(new Throwable[] { clear, close }, diagnostic.getSuppressed());
            verify(statement).close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void update_callableCleanupLoggerThrowsVmError_keepsTheFirstVmError(final boolean fatalExecution) throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final Throwable execution = fatalExecution ? new StackOverflowError("update") : new SQLException("update");
            final SQLException clear = new SQLException("clear parameters");
            final InternalError diagnostic = new InternalError("appender");
            final AtomicInteger releases = new AtomicInteger();
            when(statement.executeUpdate()).thenThrow(execution);
            doThrow(clear).when(statement).clearParameters();
            final CallableQuery cq = new CallableQuery(statement).onClose(releases::incrementAndGet);

            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to clear parameters", failures, () -> diagnostic,
                    () -> assertSame(fatalExecution ? execution : diagnostic, assertThrows(VirtualMachineError.class, cq::update)));

            assertEquals(1, failures.get());
            assertEquals(1, releases.get());
            assertArrayEquals(fatalExecution ? new Throwable[] { clear } : new Throwable[] { clear, execution }, diagnostic.getSuppressed());
            assertArrayEquals(fatalExecution ? new Throwable[] { diagnostic } : new Throwable[0], execution.getSuppressed());
            verify(statement).close();
        }

        @Test
        void failedCancellationDiagnosticDoesNotEscapeCancel() throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw new IllegalStateException("close");
            });
            final AtomicReference<Runnable> queued = new AtomicReference<>();
            final var future = pq.callAsync(q -> 1, queued::set);

            withLoggerFailingOn(AbstractQuery.class, "after asynchronous task cancellation", failures, () -> assertTrue(future.cancel(false)));

            queued.get().run();
            assertEquals(1, failures.get());
            assertTrue(future.isCancelled());
            verify(statement).close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void cancel_cleanupAndDiagnosticFail_onlyPropagatesVmFailures(final boolean fatal) throws SQLException {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final IllegalStateException close = new IllegalStateException("close");
            final Error diagnostic = fatal ? new InternalError("appender") : new AssertionError("appender");
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw close;
            });
            final AtomicReference<Runnable> queued = new AtomicReference<>();
            final var future = pq.callAsync(q -> 1, queued::set);

            withLoggerThrowingErrorOn(AbstractQuery.class, "after asynchronous task cancellation", failures, () -> diagnostic, () -> {
                if (fatal) {
                    assertSame(diagnostic, assertThrows(InternalError.class, () -> future.cancel(false)));
                    assertArrayEquals(new Throwable[] { close }, diagnostic.getSuppressed());
                } else {
                    assertTrue(future.cancel(false));
                }
            });

            queued.get().run();
            assertEquals(1, failures.get());
            assertTrue(future.isCancelled());
            verify(statement).close();
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
        void failedStreamingProbeClosesTheAcquiredCursorOfAReusableProcedure(final boolean fatalClose, final boolean fatalDrain) throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final AssertionError diagnostic = new AssertionError("appender");
            final Throwable close = fatalClose ? new InternalError("cursor") : new SQLException("cursor");
            final StackOverflowError drain = new StackOverflowError("drain");
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(rows);
            when(statement.getUpdateCount()).thenReturn(-1);
            when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
            doThrow(close).when(rows).close();
            if (fatalDrain) {
                when(statement.getMoreResults()).thenThrow(drain);
            }

            try (CallableQuery cq = new CallableQuery(statement).closeAfterExecution(false)) {
                final Throwable first = fatalClose ? close : diagnostic;
                withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                        () -> assertSame(fatalDrain && !fatalClose ? drain : first, assertThrows(Error.class, cq::exists)));
                assertEquals(1, failures.get());
                verify(rows).close();
                verify(statement).getMoreResults();
                if (fatalClose) {
                    assertArrayEquals(fatalDrain ? new Throwable[] { diagnostic, drain } : new Throwable[] { diagnostic }, close.getSuppressed());
                } else {
                    assertArrayEquals(new Throwable[] { close }, diagnostic.getSuppressed());
                    if (fatalDrain) {
                        assertArrayEquals(new Throwable[] { diagnostic }, drain.getSuppressed());
                    }
                }
            }
        }

        @ParameterizedTest
        @CsvSource({ "true,false", "true,true", "false,false", "false,true" })
        void failedStreamingDiagnosticBeforeOutParametersReleasesThePendingResults(final boolean startsWithRows, final boolean drainFails) throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final AssertionError diagnostic = new AssertionError("appender");
            final SQLException drain = new SQLException("drain");
            when(statement.execute()).thenReturn(startsWithRows);
            when(statement.getUpdateCount()).thenReturn(startsWithRows ? -1 : 1, -1);
            when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
            if (drainFails) {
                when(statement.getMoreResults()).thenThrow(drain);
            }

            try (CallableQuery cq = new CallableQuery(statement).closeAfterExecution(false)) {
                cq.registerOutParameter(1, java.sql.Types.INTEGER);
                withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                        () -> assertSame(diagnostic, assertThrows(AssertionError.class, cq::executeAndGetOutParameters)));
                assertEquals(1, failures.get());
                verify(statement).getMoreResults();
                verify(statement, never()).getInt(1);
                verify(statement, never()).close();
                assertArrayEquals(drainFails ? new Throwable[] { drain } : new Throwable[0], diagnostic.getSuppressed());
            }
        }

        @Test
        void failedStreamingDiagnosticStillReadsAndClosesProcedureResult() throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(rows);
            when(statement.getUpdateCount()).thenReturn(-1);
            when(statement.getFetchSize()).thenThrow(new IllegalStateException("driver"));
            when(rows.next()).thenReturn(true, false);
            final CallableQuery cq = new CallableQuery(statement);

            withLoggerFailingOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> assertDoesNotThrow(() -> assertTrue(cq.exists())));

            assertEquals(1, failures.get());
            verify(rows).close();
            verify(statement).close();
        }

        @ParameterizedTest(name = "traverse={0}, cursor={1}, close fails={2}")
        @CsvSource({ "false,true,false", "false,true,true", "false,false,false", "true,true,false" })
        void aFailedStreamingDiagnosticReleasesAnyPendingCursor(final boolean traverse, final boolean hasCursor, final boolean closeFails) throws SQLException {
            final CallableStatement statement = mock(CallableStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final AssertionError diagnostic = new AssertionError("appender");
            final SQLException close = new SQLException("cursor close");
            when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
            when(statement.getResultSet()).thenReturn(hasCursor ? rows : null);
            if (closeFails) {
                doThrow(close).when(rows).close();
            }

            try (var results = JdbcUtil.streamAllResultSets(statement)) {
                withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                        () -> assertSame(diagnostic, assertThrows(AssertionError.class, traverse ? results::toList : results::close)));
            }

            assertEquals(1, failures.get());
            verify(statement).getFetchSize();
            verify(statement).getResultSet();
            verify(rows, times(hasCursor ? 1 : 0)).close();
            verify(statement, never()).close();
            assertArrayEquals(closeFails ? new Throwable[] { close } : new Throwable[0], diagnostic.getSuppressed());
        }
    }
}
