package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;

class AbstractQueryTest extends AbstractQueryTestSupport {

    // -------------------------------------------------------------------------
    // Construction & static metadata
    // -------------------------------------------------------------------------

    @Test
    public void testConstructorRejectsNullStatement() {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new TestQuery(null));

        assertTrue(thrown.getMessage().contains("stmt"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testStaticSetsAreUnmodifiableAndPopulated() throws Exception {
        final Field field = AbstractQuery.class.getDeclaredField("stmtParameterClasses");
        assertTrue(Modifier.isPrivate(field.getModifiers()));
        field.setAccessible(true);
        final Set<Class<?>> stmtParameterClasses = (Set<Class<?>>) field.get(null);

        assertFalse(stmtParameterClasses.contains(int.class));
        assertTrue(stmtParameterClasses.contains(Integer.class));
        assertTrue(stmtParameterClasses.contains(byte[].class));
        assertFalse(stmtParameterClasses.contains(Integer[].class));
        assertFalse(stmtParameterClasses.contains(Object.class));
        assertThrows(UnsupportedOperationException.class, () -> stmtParameterClasses.add(Object.class));
        assertThrows(UnsupportedOperationException.class, () -> AbstractQuery.VALID_SQL_TYPES.add(999999));
    }

    // -------------------------------------------------------------------------
    // Argument & closed-state validation
    // -------------------------------------------------------------------------

    @Tag("2025")
    @DisplayName("assertNotClosed should include class name in error message")
    @Test
    public void testAssertNotClosed_ErrorMessageContainsClassName() {
        query.close();

        final IllegalStateException ise = assertThrows(IllegalStateException.class, () -> query.update());
        assertTrue(ise.getMessage().contains("TestQuery"));
        assertTrue(ise.getMessage().contains("closed"));
    }

    @Test
    public void testCheckArgNotNull_NullArg_ThrowsIllegalArgument() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.checkArgNotNull(null, "myParam"));
        assertTrue(iae.getMessage().contains("myParam"));
    }

    @Test
    public void testCheckArgNotNull_CloseHandlerThrows_SuppressedException() {
        final RuntimeException closeEx = new RuntimeException("close handler failed");
        query.onClose(() -> {
            throw closeEx;
        });

        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.checkArgNotNull(null, "someArg"));

        assertTrue(iae.getMessage().contains("someArg"));
        assertEquals(1, iae.getSuppressed().length);
        assertSame(closeEx, iae.getSuppressed()[0]);
    }

    @Test
    public void testCheckArgNotNull_CloseHandlerThrowsError_SuppressedException() {
        final AssertionError closeError = new AssertionError("close handler failed");
        query.onClose(() -> {
            throw closeError;
        });

        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.checkArgNotNull(null, "someArg"));

        assertTrue(iae.getMessage().contains("someArg"));
        assertEquals(1, iae.getSuppressed().length);
        assertSame(closeError, iae.getSuppressed()[0]);
    }

    @Test
    public void testCheckArg_FalseCondition_ThrowsIllegalArgument() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.checkArgument(false, "condition must be true"));
        assertEquals("condition must be true", iae.getMessage());
    }

    @Test
    public void testCheckArg_CloseHandlerThrows_SuppressedException() {
        final RuntimeException closeEx = new RuntimeException("close handler failed");
        query.onClose(() -> {
            throw closeEx;
        });

        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.checkArgument(false, "bad condition"));

        assertEquals("bad condition", iae.getMessage());
        assertEquals(1, iae.getSuppressed().length);
        assertSame(closeEx, iae.getSuppressed()[0]);
    }

    // Closed-query state is checked before input-parameter validation on execution methods.
    @Test
    @Tag("2025")
    public void testDelegatingOverloads_ClosedQueryValidationPriority() {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.query((Class<?>) null));
        assertThrows(IllegalStateException.class, () -> query.list((Class<String>) null));
        assertThrows(IllegalStateException.class, () -> query.stream((Class<String>) null));
        assertThrows(IllegalStateException.class, () -> query.foreach((Consumer<DisposableObjArray>) null));
        assertThrows(IllegalStateException.class, () -> query.foreach(String.class, null));
    }

    // Statement settings, batch staging, configuration, and execution retain the query-state check.
    @Test
    @Tag("2025")
    public void testStatementOperations_ClosedQuery_ThrowIllegalState() throws SQLException {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.setFetchSize(100));
        assertThrows(IllegalStateException.class, () -> query.setMaxRows(10));
        assertThrows(IllegalStateException.class, () -> query.setLargeMaxRows(10L));
        assertThrows(IllegalStateException.class, () -> query.setMaxFieldSize(256));
        assertThrows(IllegalStateException.class, () -> query.setQueryTimeout(5));
        assertThrows(IllegalStateException.class, () -> query.setFetchDirection(FetchDirection.FORWARD));
        assertThrows(IllegalStateException.class, () -> query.addBatch());
        assertThrows(IllegalStateException.class, () -> query.configureStatement(stmt -> stmt.setPoolable(false)));

        // Execution methods keep the fail-fast IllegalStateException.
        assertThrows(IllegalStateException.class, () -> query.exists());
        assertThrows(IllegalStateException.class, () -> query.update());
        assertThrows(IllegalStateException.class, () -> query.list());
    }

    @Test
    public void testNullOnCloseDoesNotRunCloseHandlersUnderQueryMonitor() {
        final CountDownLatch registrationFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> registrationFailure = new AtomicReference<>();

        query.onClose(() -> {
            final Thread registration = new Thread(() -> {
                try {
                    assertThrows(IllegalStateException.class, () -> query.onClose(() -> {
                    }));
                } catch (final Throwable e) {
                    registrationFailure.set(e);
                } finally {
                    registrationFinished.countDown();
                }
            }, "registration-from-close-handler");

            registration.start();

            try {
                assertTrue(registrationFinished.await(1, TimeUnit.SECONDS), "close handler must not hold the monitor needed by another lifecycle call");
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });

        assertThrows(IllegalArgumentException.class, () -> query.onClose(null));
        assertTrue(query.isClosed);
        assertNull(registrationFailure.get());
    }

    // -------------------------------------------------------------------------
    // Batch action & statement configuration
    // -------------------------------------------------------------------------

    @Test
    public void testConfigAddBatchAction() throws SQLException {
        query.configAddBatchAction((it, stmt) -> stmt.setInt(9, 99));

        final TestQuery result = query.addBatch();

        assertSame(query, result);
        verify(preparedStatement).setInt(9, 99);
        verify(preparedStatement, never()).addBatch();
    }

    @Test
    public void testConfigAddBatchActionRejectsNullAndPreservesClosedStatePrecedence() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.configAddBatchAction(null));

        assertTrue(failure.getMessage().contains("addBatchAction"));
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
        verify(preparedStatement, never()).addBatch();

        Mockito.clearInvocations(preparedStatement);
        assertThrows(IllegalStateException.class, () -> query.configAddBatchAction(null));
        Mockito.verifyNoInteractions(preparedStatement);
    }

    @Test
    public void testConfigStmt_Consumer_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.configureStatement((Throwables.Consumer<PreparedStatement, SQLException>) stmt -> {
            throw new SQLException("configureStatement failed");
        }));
    }

    @Test
    public void testConfigStmt_BiConsumer_ThrowsClosesQuery() {
        assertThrows(SQLException.class, () -> query.configureStatement((Throwables.BiConsumer<TestQuery, PreparedStatement, SQLException>) (q, stmt) -> {
            throw new SQLException("configureStatement BiConsumer failed");
        }));
    }

    // -------------------------------------------------------------------------
    // Statement settings, fetch size/direction/limits tracking & restoration
    // -------------------------------------------------------------------------

    @Test
    public void testStatementConfigSetters_DriverFailure_ClosesQueryAndRethrows() throws SQLException {
        final List<Throwables.Consumer<TestQuery, Exception>> setterCalls = Arrays.asList( //
                q -> q.setFetchDirection(FetchDirection.FORWARD), //
                TestQuery::setFetchDirectionToForward, //
                q -> q.setFetchSize(100), //
                q -> q.setMaxFieldSize(1024), //
                q -> q.setMaxRows(10), //
                q -> q.setLargeMaxRows(10L), //
                q -> q.setQueryTimeout(30));

        for (int i = 0; i < setterCalls.size(); i++) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException driverFailure = new SQLException("driver rejected setter " + i);
            doThrow(driverFailure).when(stmt).setFetchDirection(anyInt());
            doThrow(driverFailure).when(stmt).setFetchSize(anyInt());
            doThrow(driverFailure).when(stmt).setMaxFieldSize(anyInt());
            doThrow(driverFailure).when(stmt).setMaxRows(anyInt());
            doThrow(driverFailure).when(stmt).setLargeMaxRows(anyLong());
            doThrow(driverFailure).when(stmt).setQueryTimeout(anyInt());

            final TestQuery q = new TestQuery(stmt);
            final AtomicInteger closeHandlerCalls = new AtomicInteger();
            q.onClose(closeHandlerCalls::incrementAndGet);

            final Throwables.Consumer<TestQuery, Exception> setterCall = setterCalls.get(i);
            final SQLException thrown = assertThrows(SQLException.class, () -> setterCall.accept(q));

            assertSame(driverFailure, thrown, "setter " + i);
            verify(stmt).close();
            assertEquals(1, closeHandlerCalls.get(), "close handler (e.g. connection release) must run for setter " + i);
            assertThrows(IllegalStateException.class, q::query, "query must be closed after failing setter " + i);
        }
    }

    @ParameterizedTest(name = "failing call: {0}")
    @ValueSource(strings = { "addBatch", "setFetchDirection", "setFetchSize", "setMaxFieldSize", "setMaxRows", "setLargeMaxRows", "setQueryTimeout",
            "configureForLargeResult" })
    void statementSetter_undeclaredCheckedExceptionClosesQueryAndIsRethrownAsItself(final String failingCall) throws SQLException {
        final IOException failure = new IOException(failingCall + " failed, undeclared");
        final Answer<Object> fail = invocation -> {
            throw failure;
        };
        final AtomicInteger connectionReleases = new AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        switch (failingCall) {
            case "addBatch" -> doAnswer(fail).when(preparedStatement).addBatch();
            case "setFetchDirection" -> doAnswer(fail).when(preparedStatement).setFetchDirection(anyInt());
            case "setFetchSize" -> doAnswer(fail).when(preparedStatement).setFetchSize(anyInt());
            case "setMaxFieldSize" -> doAnswer(fail).when(preparedStatement).setMaxFieldSize(anyInt());
            case "setMaxRows" -> doAnswer(fail).when(preparedStatement).setMaxRows(anyInt());
            case "setLargeMaxRows" -> doAnswer(fail).when(preparedStatement).setLargeMaxRows(anyLong());
            case "setQueryTimeout" -> doAnswer(fail).when(preparedStatement).setQueryTimeout(anyInt());
            case "configureForLargeResult" -> when(preparedStatement.getFetchSize()).thenAnswer(fail);
            default -> throw new AssertionError(failingCall);
        }

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            switch (failingCall) {
                case "addBatch" -> query.addBatch();
                case "setFetchDirection" -> query.setFetchDirection(FetchDirection.FORWARD);
                case "setFetchSize" -> query.setFetchSize(500);
                case "setMaxFieldSize" -> query.setMaxFieldSize(400);
                case "setMaxRows" -> query.setMaxRows(500);
                case "setLargeMaxRows" -> query.setLargeMaxRows(500L);
                case "setQueryTimeout" -> query.setQueryTimeout(60);
                case "configureForLargeResult" -> query.configureForLargeResult();
                default -> throw new AssertionError(failingCall);
            }
        });

        assertSame(failure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
    }

    @ParameterizedTest(name = "failing call: {0}")
    @ValueSource(strings = { "addBatch", "setMaxRows", "configureForLargeResult" })
    void statementSetter_sqlExceptionClosesQueryAndIsRethrownAsItself(final String failingCall) throws SQLException {
        final SQLException failure = new SQLException(failingCall + " failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        switch (failingCall) {
            case "addBatch" -> doThrow(failure).when(preparedStatement).addBatch();
            case "setMaxRows" -> doThrow(failure).when(preparedStatement).setMaxRows(anyInt());
            case "configureForLargeResult" -> when(preparedStatement.getFetchSize()).thenThrow(failure);
            default -> throw new AssertionError(failingCall);
        }

        final SQLException thrown = assertThrows(SQLException.class, () -> {
            switch (failingCall) {
                case "addBatch" -> query.addBatch();
                case "setMaxRows" -> query.setMaxRows(500);
                case "configureForLargeResult" -> query.configureForLargeResult();
                default -> throw new AssertionError(failingCall);
            }
        });

        assertSame(failure, thrown);
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
    }

    @Test
    public void testStatementSettersDoNotReplayRejectedSetterOnCloseAndConfigureForLargeResultRestores() throws SQLException {
        final PreparedStatement failingDirStmt = mock(PreparedStatement.class);
        when(failingDirStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        doThrow(new SQLException("direction rejected")).when(failingDirStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery failingDirQuery = new TestQuery(failingDirStmt);
        assertThrows(SQLException.class, () -> failingDirQuery.setFetchDirection(FetchDirection.FORWARD));
        assertTrue(failingDirQuery.isClosed);
        verify(failingDirStmt, never()).setFetchDirection(ResultSet.FETCH_REVERSE);

        final PreparedStatement failingFetchStmt = mock(PreparedStatement.class);
        when(failingFetchStmt.getFetchSize()).thenReturn(25);
        doThrow(new SQLException("fetch size rejected")).when(failingFetchStmt).setFetchSize(-999);
        final TestQuery failingFetchQuery = new TestQuery(failingFetchStmt);
        assertThrows(SQLException.class, () -> failingFetchQuery.setFetchSize(-999));
        assertTrue(failingFetchQuery.isClosed);
        verify(failingFetchStmt, never()).setFetchSize(25);

        // configureForLargeResult preserves negative streaming fetchSize (e.g. MySQL Integer.MIN_VALUE)
        final PreparedStatement mysqlStreamingStmt = mock(PreparedStatement.class);
        when(mysqlStreamingStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_UNKNOWN);
        when(mysqlStreamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        final TestQuery streamingQuery = new TestQuery(mysqlStreamingStmt);
        streamingQuery.configureForLargeResult();
        verify(mysqlStreamingStmt, never()).setFetchSize(anyInt());
        streamingQuery.close();
        verify(mysqlStreamingStmt).setFetchDirection(ResultSet.FETCH_UNKNOWN);

        // configureForLargeResult upgrades non-negative fetchSize and restores it on close
        final PreparedStatement pooledStmt = mock(PreparedStatement.class);
        when(pooledStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(pooledStmt.getFetchSize()).thenReturn(10);
        final TestQuery largeQuery = new TestQuery(pooledStmt);
        largeQuery.configureForLargeResult();
        verify(pooledStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(pooledStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        largeQuery.close();
        verify(pooledStmt).setFetchDirection(ResultSet.FETCH_REVERSE);
        verify(pooledStmt).setFetchSize(10);
    }

    @Test
    public void testRejectedMaxFieldSizeMaxRowsAndQueryTimeoutAreNotReplayedOnClose() throws SQLException {
        final PreparedStatement fieldSizeStmt = mock(PreparedStatement.class);
        final SQLException fieldSizeRejected = new SQLException("max field size rejected");
        when(fieldSizeStmt.getMaxFieldSize()).thenReturn(77);
        doThrow(fieldSizeRejected).when(fieldSizeStmt).setMaxFieldSize(-1);
        final TestQuery fieldSizeQuery = new TestQuery(fieldSizeStmt);
        assertSame(fieldSizeRejected, assertThrows(SQLException.class, () -> fieldSizeQuery.setMaxFieldSize(-1)));
        assertTrue(fieldSizeQuery.isClosed);
        verify(fieldSizeStmt).close();
        verify(fieldSizeStmt, never()).setMaxFieldSize(77);

        final PreparedStatement maxRowsStmt = mock(PreparedStatement.class);
        final SQLException maxRowsRejected = new SQLException("max rows rejected");
        when(maxRowsStmt.getMaxRows()).thenReturn(77);
        doThrow(maxRowsRejected).when(maxRowsStmt).setMaxRows(-1);
        final TestQuery maxRowsQuery = new TestQuery(maxRowsStmt);
        assertSame(maxRowsRejected, assertThrows(SQLException.class, () -> maxRowsQuery.setMaxRows(-1)));
        assertTrue(maxRowsQuery.isClosed);
        verify(maxRowsStmt).close();
        verify(maxRowsStmt, never()).setMaxRows(77);
        verify(maxRowsStmt, never()).setLargeMaxRows(anyLong());

        final PreparedStatement timeoutStmt = mock(PreparedStatement.class);
        final SQLException timeoutRejected = new SQLException("query timeout rejected");
        when(timeoutStmt.getQueryTimeout()).thenReturn(77);
        doThrow(timeoutRejected).when(timeoutStmt).setQueryTimeout(-1);
        final TestQuery timeoutQuery = new TestQuery(timeoutStmt);
        assertSame(timeoutRejected, assertThrows(SQLException.class, () -> timeoutQuery.setQueryTimeout(-1)));
        assertTrue(timeoutQuery.isClosed);
        verify(timeoutStmt).close();
        verify(timeoutStmt, never()).setQueryTimeout(77);

        // Accepted values are restored on close.
        final PreparedStatement acceptingStmt = mock(PreparedStatement.class);
        when(acceptingStmt.getMaxFieldSize()).thenReturn(11);
        when(acceptingStmt.getMaxRows()).thenReturn(22);
        when(acceptingStmt.getQueryTimeout()).thenReturn(33);
        final TestQuery acceptingQuery = new TestQuery(acceptingStmt);
        acceptingQuery.setMaxFieldSize(1).setMaxRows(2).setQueryTimeout(3);
        acceptingQuery.close();
        verify(acceptingStmt).setMaxFieldSize(11);
        verify(acceptingStmt).setMaxRows(22);
        verify(acceptingStmt).setQueryTimeout(33);
    }

    @Test
    public void testRejectedImplicitForwardFetchDirectionIsNotReplayedOnClose() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException rejected = new SQLException("fetch direction not supported");
        when(stmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        doThrow(rejected).when(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery autoClosing = new TestQuery(stmt);

        assertSame(rejected, assertThrows(SQLException.class, () -> autoClosing.list((Jdbc.RowMapper<Integer>) rs -> 1)));
        assertTrue(autoClosing.isClosed);
        verify(stmt).close();
        verify(stmt, never()).executeQuery();
        verify(stmt, never()).setFetchDirection(ResultSet.FETCH_REVERSE);

        final PreparedStatement reusedStmt = mock(PreparedStatement.class);
        final ResultSet emptyRs = mock(ResultSet.class);
        when(reusedStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(reusedStmt.executeQuery()).thenReturn(emptyRs);
        doThrow(rejected).doNothing().when(reusedStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery reused = new TestQuery(reusedStmt).closeAfterExecution(false);

        assertSame(rejected, assertThrows(SQLException.class, () -> reused.list((Jdbc.RowMapper<Integer>) rs -> 1)));
        assertFalse(reused.isClosed);
        assertEquals(List.of(), reused.list((Jdbc.RowMapper<Integer>) rs -> 1));
        reused.close();
        verify(reusedStmt, times(1)).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void restoresLargerFetchSizeAfterRemovingTheTemporaryRowLimit(final boolean largeLimit) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             PreparedStatement physical = connection.prepareStatement("select 1")) {
            physical.setFetchSize(100);
            // A pool returns the physical statement to its cache when the logical handle closes.
            final PreparedStatement pooled = mock(PreparedStatement.class, delegatesTo(physical));
            doNothing().when(pooled).close();
            try (PreparedQuery pq = new PreparedQuery(pooled)) {
                pq.setFetchSize(5);
                if (largeLimit) {
                    pq.setLargeMaxRows(10L);
                } else {
                    pq.setMaxRows(10);
                }
            }

            verify(pooled).close();
            assertEquals(0, physical.getMaxRows());
            assertEquals(100, physical.getFetchSize());
        }
    }

    // The statement arrives with a row limit of its own below its fetch size: H2 accepts that state, but its setFetchSize
    // rejects the original size while the limit is in place.
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "explicit", "hint", "lowered", "raised" })
    void close_fetchSizeAboveTheStatementsOwnRowLimit_restoresFetchSizeAndLimit(final String change) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             PreparedStatement physical = connection.prepareStatement("select 1")) {
            physical.setFetchSize(100);
            physical.setMaxRows(3);
            final PreparedStatement pooled = mock(PreparedStatement.class, delegatesTo(physical));
            doNothing().when(pooled).close();
            try (PreparedQuery pq = new PreparedQuery(pooled)) {
                switch (change) {
                    case "explicit" -> pq.setFetchSize(2);
                    case "hint" -> pq.setFetchSizeHint(1);
                    case "lowered" -> pq.setMaxRows(2).setFetchSize(1);
                    case "raised" -> pq.setMaxRows(50).setFetchSize(20);
                    default -> throw new AssertionError(change);
                }
                assertEquals(change.equals("raised") ? 20 : change.equals("explicit") ? 2 : 1, physical.getFetchSize());
            }

            verify(pooled).close();
            assertEquals(100, physical.getFetchSize());
            assertEquals(3, physical.getMaxRows());
        }
    }

    @Test
    void close_rejectedFetchSizeReset_liftsTheRowLimitOnlyWhenItExplainsTheRejection() throws SQLException {
        // No limit, a limit that admits the original size, and a failure that is not the driver's rejection of the value.
        for (final int limit : new int[] { 0, 100, 200, 3 }) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.getFetchSize()).thenReturn(100);
            final PreparedQuery pq = new PreparedQuery(stmt).setFetchSize(2);
            when(stmt.getMaxRows()).thenReturn(limit);
            doThrow(limit == 3 ? new IllegalStateException("broken proxy") : new SQLException("reset")).when(stmt).setFetchSize(100);

            pq.close();

            verify(stmt, times(1)).setFetchSize(100);
            verify(stmt, never()).setMaxRows(anyInt());
            verify(stmt).close();
        }
    }

    @Test
    void close_failedRetryOfTheFetchSizeReset_putsTheRowLimitBackAndKeepsBothFailures() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException reset = new SQLException("reset");
        final SQLException retry = new SQLException("retry");
        when(stmt.getFetchSize()).thenReturn(100);
        when(stmt.getQueryTimeout()).thenReturn(30);
        final PreparedQuery pq = new PreparedQuery(stmt).setFetchSize(2).setQueryTimeout(60);
        when(stmt.getMaxRows()).thenReturn(3);
        doThrow(reset, retry).when(stmt).setFetchSize(100);

        pq.close();

        final InOrder order = inOrder(stmt);
        order.verify(stmt).setMaxRows(0);
        order.verify(stmt).setMaxRows(3);
        order.verify(stmt).setQueryTimeout(30);
        order.verify(stmt).close();
        verify(stmt, times(2)).setFetchSize(100);
        assertArrayEquals(new Throwable[] { retry }, reset.getSuppressed());
    }

    @Test
    void close_errorFromTheRetryOfTheFetchSizeReset_propagatesAfterTheLimitIsPutBackAndTheStatementClosed() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError fatal = new AssertionError("retry");
        when(stmt.getFetchSize()).thenReturn(100);
        final PreparedQuery pq = new PreparedQuery(stmt).setFetchSize(2);
        when(stmt.getMaxRows()).thenReturn(3);
        doThrow(new SQLException("reset")).doThrow(fatal).when(stmt).setFetchSize(100);

        assertSame(fatal, assertThrows(AssertionError.class, pq::close));

        final InOrder order = inOrder(stmt);
        order.verify(stmt).setMaxRows(0);
        order.verify(stmt).setMaxRows(3);
        order.verify(stmt).close();
    }

    // Whichever of the two calls throws the Error, the SQLException of the other one must not take its place.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void close_errorAndSqlExceptionFromTheRetryOfTheFetchSizeReset_propagatesTheError(final boolean errorFromTheLimit) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError fatal = new AssertionError("driver bug");
        final SQLException other = new SQLException("other call failed");
        when(stmt.getFetchSize()).thenReturn(100);
        final PreparedQuery pq = new PreparedQuery(stmt).setFetchSize(2);
        when(stmt.getMaxRows()).thenReturn(3);
        doThrow(new SQLException("reset")).doThrow(errorFromTheLimit ? other : fatal).when(stmt).setFetchSize(100);
        doThrow(errorFromTheLimit ? fatal : other).when(stmt).setMaxRows(3);

        assertSame(fatal, assertThrows(AssertionError.class, pq::close));

        assertArrayEquals(new Throwable[] { other }, fatal.getSuppressed());
        verify(stmt).close();
    }

    @Test
    void lastLimitDeterminesResetOrderEvenWhenSwitchingLimitSetters() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getLargeMaxRows()).thenReturn(20L);
        when(stmt.getFetchSize()).thenReturn(5);

        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.setLargeMaxRows(10L).setMaxRows(0).setFetchSize(100);
        }

        final InOrder order = inOrder(stmt);
        order.verify(stmt).setFetchSize(5);
        order.verify(stmt).setLargeMaxRows(20L);
        order.verify(stmt).close();
    }

    @Test
    void optionalFetchSettingsTreatLegacyUnsupportedStatesIndependently() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchDirection()).thenThrow(new SQLException("direction unavailable", "HYC00"));
        when(stmt.getMaxRows()).thenThrow(new SQLException("row limit unavailable", "S1C00"));
        when(stmt.getFetchSize()).thenReturn(4);
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.configureForLargeResult();
        }
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(4);
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "0A000", "0A123", "HYC00", "S1C00" })
    void unsupportedHintsDoNotRelaxExplicitSettingsOrRequiredStreamingChanges(final String state) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("unsupported fetch", state);
        doThrow(failure).when(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        doThrow(failure).when(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.configureForLargeResult();
            assertSame(failure, assertThrows(SQLException.class, () -> pq.setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET)));
        }
        verify(stmt).close();

        final PreparedStatement streaming = mock(PreparedStatement.class);
        when(streaming.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        doThrow(failure).when(streaming).setFetchSize(10);
        assertSame(failure, assertThrows(SQLException.class, () -> AbstractQuery.applyAutomaticFetchSize(streaming, 10, true, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "direction", "size", "limit" })
    void optionalFetchSettingsPropagateConnectionFailuresAndCloseTheQuery(final String operation) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("connection lost", "08006");
        switch (operation) {
            case "direction" -> when(stmt.getFetchDirection()).thenThrow(failure);
            case "size" -> when(stmt.getFetchSize()).thenThrow(failure);
            case "limit" -> when(stmt.getMaxRows()).thenThrow(failure);
            default -> throw new AssertionError(operation);
        }
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            assertSame(failure, assertThrows(SQLException.class, pq::configureForLargeResult));
            verify(stmt).close();
        }
    }

    @Test
    void largeResultUsesOneFetchSizeReadAndRestoresTheFirstValue() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchSize()).thenReturn(7).thenThrow(new SQLException("unexpected second read"));
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.configureForLargeResult().setFetchSize(31);
        }
        verify(stmt).getFetchSize();
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(31);
        verify(stmt).setFetchSize(7);
    }

    @Test
    void largeResultPreservesEarlierSnapshotWhenSizeWasAlreadyChanged() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchSize()).thenReturn(7, 19);
        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.setFetchSize(19).configureForLargeResult();
        }
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(19);
        verify(stmt).setFetchSize(7);
    }

    // -------------------------------------------------------------------------
    // General query execution / predicate / failure precedence checks
    // -------------------------------------------------------------------------

    @Test
    public void testIfExistsOrElse_BiRowConsumer_OrElseActionRuns() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(false);

        final boolean[] called = { false };
        query.ifExistsOrElse((r, labels) -> {
        }, () -> called[0] = true);

        assertTrue(called[0]);
    }

    @Test
    public void testAllMatch_BiRowFilter_ReturnsFalseWhenRowFails() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(true, false);

        final boolean result = query.allMatch((r, labels) -> false);

        assertFalse(result);
    }

    @Test
    public void testInsert_NoGeneratedKey_ReturnsEmpty() throws SQLException {
        final ResultSet generatedKeys = mock(ResultSet.class);
        when(preparedStatement.getGeneratedKeys()).thenReturn(generatedKeys);
        when(generatedKeys.next()).thenReturn(false);

        final com.landawn.abacus.util.u.Optional<?> result = query.insert((Jdbc.BiRowMapper<Long>) (rs, cols) -> rs.getLong(1),
                id -> id == null || (Long) id == 0L);
        assertTrue(result.isEmpty());
    }

    @Test
    public void testExecutionFailureRemainsPrimaryWhenAutomaticCloseHandlerFails() throws SQLException {
        final SQLException executionFailure = new SQLException("query failed");
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        when(preparedStatement.executeQuery()).thenThrow(executionFailure);
        query.onClose(() -> {
            throw closeFailure;
        });

        final SQLException thrown = assertThrows(SQLException.class, query::queryForBoolean);

        assertSame(executionFailure, thrown);
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
    }
}
