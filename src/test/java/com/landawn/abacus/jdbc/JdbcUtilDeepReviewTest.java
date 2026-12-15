package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.function.TriConsumer;
import com.landawn.abacus.util.stream.Stream;

public class JdbcUtilDeepReviewTest extends TestBase {

    private static DataSource ds;

    @BeforeAll
    static void setUpDataSource() throws Exception {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:jdbcutil_deep_review;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcUtil.execute(ds, "CREATE TABLE dr_ju_item (id INT PRIMARY KEY, name VARCHAR(64))");
    }

    @AfterAll
    static void tearDownDataSource() throws Exception {
        if (ds instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    public static class SideEffectAndObjectPayloadBean {
        static final AtomicInteger getterCalls = new AtomicInteger();
        private String label;
        private Object payload;

        public String getLabel() {
            getterCalls.incrementAndGet();
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    @Test
    void testPoolSizeBoundsValidation() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createHikariDataSource("jdbc:h2:mem:bad_hikari", "sa", "", 6, 5));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createC3p0DataSource("jdbc:h2:mem:bad_c3p0_neg_min", "sa", "", -1, 5));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createC3p0DataSource("jdbc:h2:mem:bad_c3p0_gt_max", "sa", "", 6, 5));
    }

    @Test
    void testLargeResultConfigurationPreservesNegativeFetchSize() throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement streamingStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(streamingStmt);
        when(streamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            verify(streamingStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(streamingStmt, never()).setFetchSize(anyInt());
        }

        final PreparedStatement defaultStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(defaultStmt);
        when(defaultStmt.getFetchSize()).thenReturn(0);

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            verify(defaultStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        }
    }

    @Test
    void testPrepareForLargeResultRestoresStatementFetchPropertiesOnClose() throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AtomicInteger fetchDirection = new AtomicInteger(ResultSet.FETCH_REVERSE);
        final AtomicInteger fetchSize = new AtomicInteger(17);

        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.getFetchDirection()).thenAnswer(inv -> fetchDirection.get());
        when(stmt.getFetchSize()).thenAnswer(inv -> fetchSize.get());
        doAnswer(inv -> {
            fetchDirection.set(inv.getArgument(0));
            return null;
        }).when(stmt).setFetchDirection(anyInt());
        doAnswer(inv -> {
            fetchSize.set(inv.getArgument(0));
            return null;
        }).when(stmt).setFetchSize(anyInt());

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection.get());
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize.get());
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection.get());
        assertEquals(17, fetchSize.get());

        try (NamedQuery nq = JdbcUtil.prepareNamedQueryForLargeResult(conn, ParsedSql.parse("SELECT :id"))) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection.get());
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize.get());
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection.get());
        assertEquals(17, fetchSize.get());
    }

    @Test
    void testSkipPropagatesPositionFailureAfterSuccessfulAbsolute() {
        final AtomicInteger getRowCount = new AtomicInteger();
        final ResultSet postGetRowThrows = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> {
                        if (getRowCount.incrementAndGet() == 1) {
                            yield 1;
                        }
                        throw new SQLException("post-absolute getRow failed");
                    }
                    case "absolute" -> true;
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.skip(postGetRowThrows, 3L));
        assertEquals("post-absolute getRow failed", thrown.getMessage());
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(postGetRowThrows.getClass()));
    }

    @Test
    void skipKeepsAbsoluteAvailableForOtherDriversSharingAnOpaqueProxyClass() throws SQLException {
        // A pool may wrap unrelated drivers in the same proxy class without exposing the driver via unwrap().
        final AtomicInteger nextCalls = new AtomicInteger();
        final ResultSet proxyAbsoluteFails = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> 0;
                    case "isAfterLast" -> false;
                    case "absolute" -> throw new SQLFeatureNotSupportedException("absolute unsupported");
                    case "next" -> nextCalls.incrementAndGet() <= 2;
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        assertEquals(2L, JdbcUtil.skip(proxyAbsoluteFails, 5L));
        final AtomicInteger position = new AtomicInteger(1);
        final ResultSet scrollable = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> position.get();
                    case "absolute" -> {
                        position.set((int) args[0]);
                        yield true;
                    }
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        assertSame(proxyAbsoluteFails.getClass(), scrollable.getClass());
        assertEquals(4L, JdbcUtil.skip(scrollable, 4L));
        assertEquals(5, position.get());
    }

    @Test
    void testEscapeMetadataPatternFastPathsAndEscaping() throws SQLException {
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        assertNull(JdbcUtil.escapeMetadataPattern(meta, null));
        assertEquals("", JdbcUtil.escapeMetadataPattern(meta, ""));
        verify(meta, never()).getSearchStringEscape();

        when(meta.getSearchStringEscape()).thenReturn("\\");
        final String plain = "PlainTableName";
        assertSame(plain, JdbcUtil.escapeMetadataPattern(meta, plain));
        assertEquals("user\\_item\\%\\\\x", JdbcUtil.escapeMetadataPattern(meta, "user_item%\\x"));
    }

    @Test
    void testPrepareBatchValidatesParametersListBeforePreparingStatement() throws SQLException {
        final Connection conn = mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareBatchStmt(conn, "INSERT INTO t VALUES (?)", null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareBatchCall(conn, "{call p(?)}", null));
        verify(conn, never()).prepareStatement(anyString());
        verify(conn, never()).prepareCall(anyString());
    }

    /** The six execution helpers that share the cleanup after execution: SQL log handling, then parameter or batch clearing. */
    enum ExecutionOp {
        QUERY, UPDATE, LARGE_UPDATE, EXECUTE, BATCH, LARGE_BATCH;

        boolean isBatch() {
            return this == BATCH || this == LARGE_BATCH;
        }

        void stubExecutionFailure(final PreparedStatement stmt, final Throwable failure) throws SQLException {
            switch (this) {
                case QUERY -> when(stmt.executeQuery()).thenThrow(failure);
                case UPDATE -> when(stmt.executeUpdate()).thenThrow(failure);
                case LARGE_UPDATE -> when(stmt.executeLargeUpdate()).thenThrow(failure);
                case EXECUTE -> when(stmt.execute()).thenThrow(failure);
                case BATCH -> when(stmt.executeBatch()).thenThrow(failure);
                case LARGE_BATCH -> when(stmt.executeLargeBatch()).thenThrow(failure);
            }
        }

        void stubSuccess(final PreparedStatement stmt, final ResultSet rs) throws SQLException {
            switch (this) {
                case QUERY -> when(stmt.executeQuery()).thenReturn(rs);
                case UPDATE -> when(stmt.executeUpdate()).thenReturn(1);
                case LARGE_UPDATE -> when(stmt.executeLargeUpdate()).thenReturn(1L);
                case EXECUTE -> when(stmt.execute()).thenReturn(false);
                case BATCH -> when(stmt.executeBatch()).thenReturn(new int[] { 1 });
                case LARGE_BATCH -> when(stmt.executeLargeBatch()).thenReturn(new long[] { 1L });
            }
        }

        void stubCleanupFailure(final PreparedStatement stmt, final Throwable failure) throws SQLException {
            if (isBatch()) {
                doThrow(failure).when(stmt).clearBatch();
            } else {
                doThrow(failure).when(stmt).clearParameters();
            }
        }

        void verifyCleanup(final PreparedStatement stmt) throws SQLException {
            if (isBatch()) {
                verify(stmt).clearBatch();
            } else {
                verify(stmt).clearParameters();
            }
        }

        Object run(final PreparedStatement stmt) throws SQLException {
            return switch (this) {
                case QUERY -> JdbcUtil.executeQuery(stmt);
                case UPDATE -> JdbcUtil.executeUpdate(stmt);
                case LARGE_UPDATE -> JdbcUtil.executeLargeUpdate(stmt);
                case EXECUTE -> JdbcUtil.execute(stmt);
                case BATCH -> JdbcUtil.executeBatch(stmt);
                case LARGE_BATCH -> JdbcUtil.executeLargeBatch(stmt);
            };
        }
    }

    static java.util.stream.Stream<Arguments> executionOpsWithAndWithoutSqlLogHandling() {
        return Arrays.stream(ExecutionOp.values()).flatMap(op -> java.util.stream.Stream.of(Arguments.of(op, true), Arguments.of(op, false)));
    }

    /**
     * Runs {@code action} with the SQL log handling of the execution helpers on ({@code handler} is registered) or off
     * ({@code null}: no handler, and SQL performance logging disabled on this thread), restoring both settings afterwards.
     */
    private static void withSqlLogHandling(final TriConsumer<String, Long, Long> handler, final Throwables.Runnable<Exception> action) throws Exception {
        final TriConsumer<String, Long, Long> previousHandler = JdbcUtil.getSqlLogHandler();
        final SqlLogConfig previousPerfLogConfig = JdbcUtil.sqlPerfLogThresholdMillis_TL.get();

        JdbcUtilTestSupport.restoreSqlLogHandler(handler);

        if (handler == null) {
            JdbcUtil.setSqlPerfLogThresholdMillis(-1);
        }

        try {
            assertEquals(handler != null, JdbcUtil.isToHandleSqlLog(JdbcUtil.sqlPerfLogConfig()));
            action.run();
        } finally {
            JdbcUtilTestSupport.restoreSqlLogHandler(previousHandler);

            if (previousPerfLogConfig == null) {
                JdbcUtil.sqlPerfLogThresholdMillis_TL.remove();
            } else {
                JdbcUtil.sqlPerfLogThresholdMillis_TL.set(previousPerfLogConfig);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ExecutionOp.class)
    void testSqlLogHandlerErrorDoesNotMaskPrimaryExecutionFailureOrSkipCleanup(final ExecutionOp op) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException primary = new SQLException("driver execution failed");
        final AssertionError handlerError = new AssertionError("handler boom");
        op.stubExecutionFailure(stmt, primary);

        withSqlLogHandling((sql, start, end) -> {
            throw handlerError;
        }, () -> {
            final SQLException caught = assertThrows(SQLException.class, () -> op.run(stmt));
            assertSame(primary, caught);
            assertArrayEquals(new Throwable[] { handlerError }, caught.getSuppressed());
            op.verifyCleanup(stmt);
        });
    }

    // The twin of the test above for the cleanup that follows the SQL log handling: an Error of clearParameters()/clearBatch()
    // must not replace the execution's failure, with and without SQL log handling (two code paths in four of the helpers).
    @ParameterizedTest(name = "{0}, sqlLogHandling={1}")
    @MethodSource("executionOpsWithAndWithoutSqlLogHandling")
    void testCleanupErrorDoesNotMaskPrimaryExecutionFailure(final ExecutionOp op, final boolean sqlLogHandling) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException primary = new SQLException("driver execution failed");
        final AssertionError cleanupError = new AssertionError("clear boom");
        final AtomicInteger handled = new AtomicInteger();
        op.stubExecutionFailure(stmt, primary);
        op.stubCleanupFailure(stmt, cleanupError);

        withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> handled.incrementAndGet() : null, () -> {
            final SQLException caught = assertThrows(SQLException.class, () -> op.run(stmt));
            assertSame(primary, caught);
            assertArrayEquals(new Throwable[] { cleanupError }, caught.getSuppressed());
            op.verifyCleanup(stmt);
        });

        assertEquals(sqlLogHandling ? 1 : 0, handled.get());
    }

    @ParameterizedTest
    @EnumSource(ExecutionOp.class)
    void testSqlLogHandlerAndCleanupErrorsAreBothSuppressedOnPrimaryExecutionFailure(final ExecutionOp op) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException primary = new SQLException("driver execution failed");
        final AssertionError handlerError = new AssertionError("handler boom");
        final AssertionError cleanupError = new AssertionError("clear boom");
        op.stubExecutionFailure(stmt, primary);
        op.stubCleanupFailure(stmt, cleanupError);

        withSqlLogHandling((sql, start, end) -> {
            throw handlerError;
        }, () -> {
            assertSame(primary, assertThrows(SQLException.class, () -> op.run(stmt)));
            assertArrayEquals(new Throwable[] { handlerError, cleanupError }, primary.getSuppressed());
        });
    }

    // BUG FIX: after a successful execution the parameter/batch clearing was told of no failure also when the SQL log handler
    // had just thrown an Error, so its own Error, thrown from the finally block, replaced the handler's (lost, not even
    // suppressed). A query's result set, which the caller never received, stayed open.
    @ParameterizedTest
    @EnumSource(ExecutionOp.class)
    void testSqlLogHandlerErrorStaysPrimaryOverCleanupErrorAfterSuccessfulExecution(final ExecutionOp op) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final LinkageError handlerError = new LinkageError("handler boom");
        final AssertionError cleanupError = new AssertionError("clear boom");
        op.stubSuccess(stmt, rs);
        op.stubCleanupFailure(stmt, cleanupError);

        withSqlLogHandling((sql, start, end) -> {
            throw handlerError;
        }, () -> {
            assertSame(handlerError, assertThrows(Error.class, () -> op.run(stmt)));
            assertArrayEquals(new Throwable[] { cleanupError }, handlerError.getSuppressed());
            op.verifyCleanup(stmt);
            verify(rs, times(op == ExecutionOp.QUERY ? 1 : 0)).close();
        });
    }

    // As documented: after a successful execution, an Error of the SQL log handler propagates; a failure of the batch clearing
    // other than an Error is attached to it (told of that failure, the clearing does not log it), while one of
    // clearParameters() is logged and ignored.
    @ParameterizedTest
    @EnumSource(ExecutionOp.class)
    void testSqlLogHandlerErrorAfterSuccessfulExecutionKeepsOnlyANonErrorBatchClearingFailure(final ExecutionOp op) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final LinkageError handlerError = new LinkageError("handler boom");
        final SQLException cleanupFailure = new SQLException("clear failed");
        op.stubSuccess(stmt, rs);
        op.stubCleanupFailure(stmt, cleanupFailure);

        withSqlLogHandling((sql, start, end) -> {
            throw handlerError;
        }, () -> {
            assertSame(handlerError, assertThrows(Error.class, () -> op.run(stmt)));
            assertArrayEquals(op.isBatch() ? new Throwable[] { cleanupFailure } : new Throwable[0], handlerError.getSuppressed());
            op.verifyCleanup(stmt);
            verify(rs, times(op == ExecutionOp.QUERY ? 1 : 0)).close();
        });
    }

    // As documented: after a failed execution, a failure of the SQL log handler other than an Error is logged, not attached; so
    // is one of clearParameters(), while one of the batch clearing is attached.
    @ParameterizedTest
    @EnumSource(ExecutionOp.class)
    void testNonErrorCleanupFailuresAfterFailedExecutionAreLoggedExceptTheBatchClearings(final ExecutionOp op) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException primary = new SQLException("driver execution failed");
        final SQLException cleanupFailure = new SQLException("clear failed");
        final AtomicInteger handled = new AtomicInteger();
        op.stubExecutionFailure(stmt, primary);
        op.stubCleanupFailure(stmt, cleanupFailure);

        withSqlLogHandling((sql, start, end) -> {
            handled.incrementAndGet();
            throw new IllegalStateException("handler runtime failure");
        }, () -> {
            assertSame(primary, assertThrows(SQLException.class, () -> op.run(stmt)));
            assertArrayEquals(op.isBatch() ? new Throwable[] { cleanupFailure } : new Throwable[0], primary.getSuppressed());
            op.verifyCleanup(stmt);
        });

        assertEquals(1, handled.get());
    }

    // BUG FIX: executeQuery dropped the result set of a successful query unclosed when the cleanup that follows threw: the
    // SQL log handler's Error, or the Error of clearParameters() (with and without SQL log handling).
    @ParameterizedTest(name = "handlerFails={0}, sqlLogHandling={1}")
    @MethodSource("executeQueryCleanupFailures")
    void testExecuteQueryClosesResultSetWhenCleanupFailsAfterSuccessfulExecution(final boolean handlerFails, final boolean sqlLogHandling) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final AssertionError cleanupError = new AssertionError("cleanup boom");
        when(stmt.executeQuery()).thenReturn(rs);

        if (!handlerFails) {
            doThrow(cleanupError).when(stmt).clearParameters();
        }

        final TriConsumer<String, Long, Long> handler = handlerFails ? (sql, start, end) -> {
            throw cleanupError;
        } : (sql, start, end) -> {
        };

        withSqlLogHandling(sqlLogHandling ? handler : null, () -> {
            assertSame(cleanupError, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt)));
            assertEquals(0, cleanupError.getSuppressed().length);
            verify(stmt).clearParameters();
            verify(rs).close();
        });
    }

    static java.util.stream.Stream<Arguments> executeQueryCleanupFailures() {
        return java.util.stream.Stream.of(Arguments.of(true, true), Arguments.of(false, true), Arguments.of(false, false));
    }

    @ParameterizedTest
    @MethodSource("executeQueryCleanupFailures")
    void executeReleasesUndeliveredResultsAndPreservesTheReusableStatement(final boolean handlerFails, final boolean sqlLogHandling) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final AssertionError failure = new AssertionError("after execute");
        when(stmt.execute()).thenReturn(true, false);
        when(stmt.getResultSet()).thenReturn(rows);
        when(stmt.getUpdateCount()).thenReturn(-1);
        if (!handlerFails) {
            doThrow(failure).doNothing().when(stmt).clearParameters();
        }

        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> {
                if (handlerFails) {
                    throw failure;
                }
            } : null, () -> assertSame(failure, assertThrows(AssertionError.class, query::execute)));

            verify(rows).close();
            verify(stmt).getMoreResults();
            verify(stmt, never()).close();
            assertFalse(query.execute());
        }
        verify(stmt).close();
    }

    @Test
    void executeKeepsTheCleanupErrorPrimaryWhenClosingTheCursorFails() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final AssertionError cleanup = new AssertionError("clear");
        final AssertionError close = new AssertionError("cursor");
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rows);
        doThrow(cleanup).when(stmt).clearParameters();
        doThrow(close).when(rows).close();

        assertSame(cleanup, assertThrows(AssertionError.class, () -> JdbcUtil.execute(stmt)));
        assertArrayEquals(new Throwable[] { close }, cleanup.getSuppressed());
        verify(stmt, never()).getMoreResults();
        verify(stmt, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { -1, 0, 7 })
    void executeCleanupRecoversAnUnreadUpdateCountOnAReusableStatement(final int count) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError primary = new AssertionError("clear");
        final SQLException lookup = new SQLException("lookup");
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenThrow(lookup).thenReturn(count, -1);
        doThrow(primary).doNothing().when(stmt).clearParameters();
        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            assertSame(primary, assertThrows(AssertionError.class, query::execute));
            assertArrayEquals(new Throwable[] { lookup }, primary.getSuppressed());
            verify(stmt, times(count < 0 ? 2 : 3)).getUpdateCount();
            verify(stmt, times(count < 0 ? 0 : 1)).getMoreResults();
            verify(stmt, never()).close();
            assertFalse(query.execute());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void executeDoesNotAdvanceAfterTheEndOrADriverFailure(final boolean failedExecution) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException execution = new SQLException("execute");
        final AssertionError cleanup = new AssertionError("clear");
        if (failedExecution) {
            when(stmt.execute()).thenThrow(execution);
        } else {
            when(stmt.execute()).thenReturn(false);
            when(stmt.getUpdateCount()).thenReturn(-1);
        }
        doThrow(cleanup).when(stmt).clearParameters();

        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            if (failedExecution) {
                assertSame(execution, assertThrows(SQLException.class, query::execute));
                assertArrayEquals(new Throwable[] { cleanup }, execution.getSuppressed());
                verify(stmt, never()).getUpdateCount();
            } else {
                assertSame(cleanup, assertThrows(AssertionError.class, query::execute));
            }
            verify(stmt, never()).getResultSet();
            verify(stmt, never()).getMoreResults();
        }
    }

    // The close of that result set is quiet: its Error is attached to the cleanup failure that propagates, an exception is
    // logged, and the interrupt flag is re-set for an undeclared InterruptedException.
    @ParameterizedTest(name = "sqlLogHandling={0}")
    @ValueSource(booleans = { true, false })
    void testExecuteQueryKeepsCleanupErrorPrimaryWhenClosingTheResultSetFails(final boolean sqlLogHandling) throws Exception {
        final AssertionError cleanupError = new AssertionError("clear boom");
        final TriConsumer<String, Long, Long> handler = sqlLogHandling ? (sql, start, end) -> {
        } : null;

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet closeErrorRs = mock(ResultSet.class);
        final AssertionError closeError = new AssertionError("close boom");
        when(stmt.executeQuery()).thenReturn(closeErrorRs);
        doThrow(cleanupError).when(stmt).clearParameters();
        doThrow(closeError).when(closeErrorRs).close();

        withSqlLogHandling(handler, () -> {
            assertSame(cleanupError, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt)));
            assertArrayEquals(new Throwable[] { closeError }, cleanupError.getSuppressed());
        });

        final PreparedStatement stmt2 = mock(PreparedStatement.class);
        final ResultSet interruptedRs = mock(ResultSet.class);
        final AssertionError cleanupError2 = new AssertionError("clear boom");
        when(stmt2.executeQuery()).thenReturn(interruptedRs);
        doThrow(cleanupError2).when(stmt2).clearParameters();
        doAnswer(inv -> {
            throw new InterruptedException("undeclared interrupt from close");
        }).when(interruptedRs).close();

        try {
            withSqlLogHandling(handler, () -> {
                assertSame(cleanupError2, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt2)));
                assertEquals(0, cleanupError2.getSuppressed().length);
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt reported by the close must not be lost");
            });
        } finally {
            Thread.interrupted();
        }
    }

    // Unchanged: a failure of clearParameters() other than an Error is logged, and the successful query's result set is
    // returned open.
    @ParameterizedTest(name = "sqlLogHandling={0}")
    @ValueSource(booleans = { true, false })
    void testExecuteQueryReturnsOpenResultSetWhenParameterClearingFailsWithAnException(final boolean sqlLogHandling) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getInt(1)).thenReturn(42);
        doThrow(new SQLException("clearParameters failed")).when(stmt).clearParameters();

        withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> {
        } : null, () -> {
            final ResultSet result = JdbcUtil.executeQuery(stmt);
            assertEquals(42, result.getInt(1));
            verify(rs, never()).close();
        });
    }

    @Test
    void testSetParametersPrevalidatesBeanPropsAndBuffersRepeatedObjectTypedReader() throws Exception {
        SideEffectAndObjectPayloadBean.getterCalls.set(0);
        final SideEffectAndObjectPayloadBean bean = new SideEffectAndObjectPayloadBean();
        bean.setLabel("alpha");

        final PreparedStatement mockStmt = mock(PreparedStatement.class);
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT :label, :missingProp"), mockStmt, new Object[] { bean }));
        assertEquals(0, SideEffectAndObjectPayloadBean.getterCalls.get(), "No bean getter should run when another named parameter is invalid");

        // Object-typed property holding a Reader bound to a repeated named parameter (:payload, :payload)
        bean.setPayload(new StringReader("streamed-clob-text"));
        final List<String> boundTexts = new ArrayList<>();
        doAnswer(inv -> {
            final Reader r = inv.getArgument(1);
            boundTexts.add(IOUtil.readAllToString(r));
            return null;
        }).when(mockStmt).setCharacterStream(anyInt(), org.mockito.ArgumentMatchers.any(Reader.class));

        JdbcUtil.setParameters(ParsedSql.parse("INSERT INTO t VALUES (:payload, :payload)"), mockStmt, new Object[] { bean });
        assertEquals(List.of("streamed-clob-text", "streamed-clob-text"), boundTexts);
    }

    @Test
    void testIterateBiRowFilterDefersColumnLabelsOnEmptyResultSet() throws SQLException {
        final ResultSet emptyRs = mock(ResultSet.class);
        when(emptyRs.next()).thenReturn(false);

        final var iter = JdbcUtil.iterate(emptyRs, (rs, labels) -> true, (rs, labels) -> labels.size());
        assertFalse(iter.hasNext());
        verify(emptyRs, never()).getMetaData();
    }

    /** A two-row result set (ids 1 and 2) whose metadata read fails {@code metadataFailures} times before it succeeds. */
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

    // BUG FIX: the column labels are read once the cursor is on the first row (so that an empty result set needs none). When
    // that read failed, the iterator forgot the row: a retried hasNext() advanced the cursor again and silently skipped it.
    @Test
    void testIterateBiRowFilterKeepsRowWhenColumnLabelReadFails() throws SQLException {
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

    // Unchanged by the pending-row flag: a row the filter rejects is skipped, and one whose filter throws is consumed.
    @Test
    void testIterateBiRowFilterStillSkipsRejectedRowsAfterColumnLabelReadFailure() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);

        final var iter = JdbcUtil.iterate(rs, (r, labels) -> r.getInt(1) == 2, (r, labels) -> labels.get(0) + "=" + r.getInt(1));

        assertThrows(UncheckedSQLException.class, iter::hasNext);
        assertEquals("id=2", iter.next());
        assertFalse(iter.hasNext());
        assertFalse(iter.hasNext());
        verify(rs, times(3)).next();
    }

    // BUG FIX: the same shape in the BiRowMapper iterator, which reads the labels in next(): the row was given up before the
    // labels were read, so a retried next() after a failed read returned the following row.
    @Test
    void testIterateBiRowMapperKeepsRowWhenColumnLabelReadFails() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);
        final Jdbc.BiRowMapper<String> rowMapper = (r, labels) -> labels.get(0) + "=" + r.getInt(1);

        final var iter = JdbcUtil.iterate(rs, rowMapper, (Runnable) null);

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

    // The pending row of a failed label read still counts for advance() and count().
    @Test
    void testIterateBiRowMapperCountsPendingRowAfterColumnLabelReadFailure() throws SQLException {
        final AtomicInteger cursorRow = new AtomicInteger();
        final ResultSet rs = twoRowsWithFailingMetadata(cursorRow, 1);
        final Jdbc.BiRowMapper<String> rowMapper = (r, labels) -> labels.get(0) + "=" + r.getInt(1);

        final var iter = JdbcUtil.iterate(rs, rowMapper, (Runnable) null);

        assertThrows(UncheckedSQLException.class, iter::next);
        assertEquals(2, iter.count());
    }

    private static final String PAGE_SQL = "SELECT id FROM dr_ju_item WHERE id > :lastId ORDER BY id LIMIT 2";
    // A distinct empty list lets the retention check identify the terminating page by identity.
    private static final List<Integer> EMPTY_PAGE = Collections.unmodifiableList(new ArrayList<>());

    /** The four {@code queryByPage} overloads taking an extractor (the two {@code Dataset} overloads delegate to them). */
    enum PageQueryOverload {
        DATA_SOURCE_RESULT_EXTRACTOR, DATA_SOURCE_BI_RESULT_EXTRACTOR, CONNECTION_RESULT_EXTRACTOR, CONNECTION_BI_RESULT_EXTRACTOR;

        /** Pages of two ids, each page starting after the last id of the previous one. */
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

    private static void resetPagedItems() throws SQLException {
        JdbcUtil.execute(ds, "DELETE FROM dr_ju_item");
        JdbcUtil.executeUpdate(ds, "INSERT INTO dr_ju_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
    }

    // Inspect reachability by identity so the check covers both a retained iterator and a retained stream,
    // without depending on garbage collection timing or the particular container used for traversal state.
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
        final Jdbc.BiRowMapper<Integer> mapper = (rs, labels) -> rs.getInt(1);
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

    // Closing the stream before it is exhausted releases the page held for the next page's parameter setter: a closed
    // stream that is still referenced (a field, a captured variable) kept the last page it had produced.
    @Tag("integration")
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void testQueryByPageReleasesPageOnEarlyClose(final PageQueryOverload overload) throws Exception {
        resetPagedItems();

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

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closedMultiResultStreamReleasesItsStatementAndExtractor(final boolean withLabels) throws Exception {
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
                assertThrows(java.util.NoSuchElementException.class, iterator::next);
                assertFalse(retains(rows, iterator, stmt));
                assertFalse(retains(rows, iterator, extractor));
                assertFalse(stmt.isClosed());
            }
        }
    }

    // Exhaustion releases the previous and terminating pages before close().
    @Tag("integration")
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void testQueryByPageReleasesPageOnExhaustion(final PageQueryOverload overload) throws Exception {
        resetPagedItems();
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

    // The named SQL is parsed once for the stream, not once more for every page query.
    @ParameterizedTest
    @EnumSource(PageQueryOverload.class)
    void testQueryByPageParsesNamedSqlOnce(final PageQueryOverload overload) throws Exception {
        resetPagedItems();
        final AtomicInteger pageQueries = new AtomicInteger();

        try (Connection conn = ds.getConnection();
             MockedStatic<ParsedSql> parsedSql = mockStatic(ParsedSql.class, CALLS_REAL_METHODS)) {
            assertEquals(List.of(List.of(1, 2), List.of(3)), overload.open(ds, conn, pageQueries).toList());
            assertEquals(3, pageQueries.get(), "two pages and the empty one that ends the stream");
            parsedSql.verify(() -> ParsedSql.parse(PAGE_SQL), times(1));
        }
    }

    @Test
    void testCheckDateTypeHandlesNullStatementAndNullConnection() throws SQLException {
        assertTrue(JdbcUtil.checkDateType((Statement) null));
        final Statement detachedStmt = mock(Statement.class);
        when(detachedStmt.getConnection()).thenReturn(null);
        assertTrue(JdbcUtil.checkDateType(detachedStmt));
    }

    @Test
    void testPostgreSqlSavepointProtectionInCreateAndDropTable() throws SQLException {
        final Connection pgConn = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        final ResultSet notExistsRs = mock(ResultSet.class);
        final ResultSet existsRs = mock(ResultSet.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final PreparedStatement failCreateStmt = mock(PreparedStatement.class);
        final PreparedStatement failDropStmt = mock(PreparedStatement.class);
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final Savepoint spDrop = mock(Savepoint.class);

        when(pgConn.getMetaData()).thenReturn(pgMeta);
        when(pgConn.getAutoCommit()).thenReturn(false);
        when(pgConn.setSavepoint()).thenReturn(spProbe, spCreate, spDrop);
        when(pgConn.getSchema()).thenReturn("public");
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(pgMeta.getSearchStringEscape()).thenReturn("\\");

        when(notExistsRs.next()).thenReturn(false);
        when(existsRs.next()).thenReturn(true, true);
        when(existsRs.getString("TABLE_NAME")).thenReturn("race_tbl");
        when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");

        // First tableExists -> false (3 case checks + SQL probe), after failed CREATE -> true, then dropTableIfExists tableExists -> true
        when(pgMeta.getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(notExistsRs,
                notExistsRs, notExistsRs, existsRs, existsRs);
        when(pgConn.prepareStatement("SELECT 1 FROM race_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" does not exist", "42P01"));
        when(pgConn.prepareStatement("CREATE TABLE race_tbl (id INT)")).thenReturn(failCreateStmt);
        when(failCreateStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" already exists", "42P07"));
        when(pgConn.prepareStatement("DROP TABLE race_tbl")).thenReturn(failDropStmt);
        when(failDropStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" does not exist", "42P01"));

        assertFalse(JdbcUtil.createTableIfNotExists(pgConn, "race_tbl", "CREATE TABLE race_tbl (id INT)"));
        verify(pgConn).rollback(spCreate);
        verify(pgConn).releaseSavepoint(spCreate);

        assertFalse(JdbcUtil.dropTableIfExists(pgConn, "race_tbl"));
        verify(pgConn).rollback(spDrop);
        verify(pgConn).releaseSavepoint(spDrop);
    }

    @Test
    void testIsTableNotExistsExceptionExcludesConnectionAndCatalogSqlStates() {
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Connection does not exist", "08003")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Role not found", "28000")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Database does not exist", "3D000")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Statement canceled: target not found", "57014")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Query timeout: result not found", "HYT00")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("permission denied: relation not found", "42501")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLTransientConnectionException("Host not found")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLNonTransientConnectionException("Connection does not exist")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLInvalidAuthorizationSpecException("Login not found")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLTimeoutException("Result not found before timeout")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLRecoverableException("Session no longer exists: connection not found")));

        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("relation \"t\" does not exist", "42P01")));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("ORA-00942: table or view does not exist", "42000", 942)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("[SQLITE_ERROR] SQL error or missing database (no such table: t)")));
    }

    @Test
    void testWriteClobToFileUsesUtf8Encoding(@TempDir final Path tempDir) throws Exception {
        final String unicodeContent = "Привет 世界 🚀 café";
        final Clob clob = mock(Clob.class);
        when(clob.getCharacterStream()).thenReturn(new StringReader(unicodeContent));

        final File out = tempDir.resolve("clob_utf8.txt").toFile();
        final long written = JdbcUtil.writeClobToFile(clob, out);

        assertEquals(unicodeContent.length(), written);
        assertArrayEquals(unicodeContent.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(out.toPath()));
        verify(clob).free();
    }

    @Test
    void testOutsideTransactionDetectsAndRollsBackLeakedTransactionWhenNoneWasActive() throws Exception {
        JdbcUtil.execute(ds, "DELETE FROM dr_ju_item");
        final AtomicReference<SqlTransaction> leakedRef = new AtomicReference<>();

        final IllegalStateException ex = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
            final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
            leakedRef.set(leaked);
            JdbcUtil.executeUpdate(ds, "INSERT INTO dr_ju_item (id, name) VALUES (99, 'leaked')");
        }));

        assertTrue(ex.getMessage().contains("JdbcUtil.runOutsideTransaction"));
        assertFalse(JdbcUtil.isInTransaction(ds), "Leaked transaction must be unregistered from the thread");
        assertEquals(SqlTransaction.Status.ROLLED_BACK, leakedRef.get().status());
        assertEquals(0, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dr_ju_item WHERE id = 99").queryForInt().orElse(-1));

        // Also verify when cmd throws an exception AND leaks a transaction: primary exception propagates with suppressed ISE
        final RuntimeException primary = assertThrows(RuntimeException.class, () -> JdbcUtil.callOutsideTransaction(ds, () -> {
            JdbcUtil.beginTransaction(ds);
            JdbcUtil.executeUpdate(ds, "INSERT INTO dr_ju_item (id, name) VALUES (100, 'leaked2')");
            throw new IllegalArgumentException("cmd boom");
        }));
        assertEquals("cmd boom", primary.getMessage());
        assertTrue(Arrays.stream(primary.getSuppressed()).anyMatch(IllegalStateException.class::isInstance));
        assertFalse(JdbcUtil.isInTransaction(ds));
        assertEquals(0, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dr_ju_item WHERE id = 100").queryForInt().orElse(-1));
    }

    @Test
    void testSpringDisabledThreadLocalHoldsNoValueAfterRead() throws Exception {
        final AtomicReference<Boolean> rawTlAfterRead = new AtomicReference<>(Boolean.TRUE);
        final Thread worker = new Thread(() -> {
            JdbcUtil.isSpringTransactionalUsed(ds);
            rawTlAfterRead.set(JdbcUtil.isSpringTransactionalDisabled_TL.get());
        });
        worker.start();
        worker.join();
        assertNull(rawTlAfterRead.get(), "Reading isSpringTransactionalUsed must leave the ThreadLocal without a value");
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void p4SneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    // ResultSetProxy wraps every JdbcUtil.executeQuery result, whatever the driver: one driver's absolute() failure must not
    // blacklist the wrapper class and force row-by-row skipping on every data source.
    @Test
    void testSkipDoesNotBlacklistResultSetProxyWhenAbsoluteFails() throws Exception {

        final AtomicInteger nextCalls = new AtomicInteger();
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(delegate.getRow()).thenReturn(0);
        when(delegate.isAfterLast()).thenReturn(false);
        when(delegate.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(delegate.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 2);

        final ResultSet wrapped = ResultSetProxy.wrap(delegate);

        try {
            assertEquals(2L, JdbcUtil.skip(wrapped, 5L));
            assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    // The failure is recorded by the driver class inside the wrapper: not recorded at all for a ResultSetProxy, every skip of
    // that driver's results retried absolute() and logged its failure.
    @Test
    void testSkipRecordsWrappedDriverClassWhenAbsoluteFails() throws Exception {

        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(delegate.getRow()).thenReturn(0);
        when(delegate.isAfterLast()).thenReturn(false);
        when(delegate.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(delegate.next()).thenReturn(true);

        try {
            assertEquals(2L, JdbcUtil.skip(ResultSetProxy.wrap(delegate), 2L));
            assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(delegate.getClass()));
            assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));

            assertEquals(3L, JdbcUtil.skip(ResultSetProxy.wrap(delegate), 3L));
            verify(delegate, times(1)).absolute(anyInt());
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    // Only a "not supported" failure of absolute() is recorded (JVM-wide, for good): a cancel, a network failure or a result set
    // closed by a timeout used to disable absolute() for every later result set of the driver.
    @Test
    void testSkipRecordsAbsoluteOnlyWhenNotSupported() throws Exception {

        final ResultSet transientFailure = mock(ResultSet.class);
        when(transientFailure.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(transientFailure.getRow()).thenReturn(0);
        when(transientFailure.isAfterLast()).thenReturn(false);
        when(transientFailure.absolute(anyInt())).thenThrow(new SQLException("Communications link failure", "08S01"),
                new SQLException("Query was cancelled", "57014"), new SQLException("Feature not supported", "0A000"));
        when(transientFailure.next()).thenReturn(true);

        try {
            // A transient failure: this call iterates, but the class is not recorded and absolute() is tried again.
            assertEquals(3L, JdbcUtil.skip(transientFailure, 3L));
            assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
            assertEquals(2L, JdbcUtil.skip(transientFailure, 2L));
            assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
            verify(transientFailure, times(2)).absolute(anyInt());

            // SQLState class 0A ("feature not supported") is recorded.
            assertEquals(2L, JdbcUtil.skip(transientFailure, 2L));
            assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
            assertEquals(4L, JdbcUtil.skip(transientFailure, 4L));
            verify(transientFailure, times(3)).absolute(anyInt());
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    @Test
    void testSkipPropagatesClosedResultSetFailureAfterTransientAbsoluteFailure() throws Exception {

        final ResultSet closedRs = mock(ResultSet.class);
        final SQLException closed = new SQLException("ResultSet closed by query timeout");
        when(closedRs.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(closedRs.getRow()).thenReturn(0);
        when(closedRs.isAfterLast()).thenReturn(false);
        when(closedRs.absolute(anyInt())).thenThrow(new SQLException("ResultSet closed by query timeout"));
        when(closedRs.next()).thenThrow(closed);

        try {
            assertSame(closed, assertThrows(SQLException.class, () -> JdbcUtil.skip(closedRs, 3L)));
            assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(closedRs.getClass()));
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    @Test
    void testIsAbsoluteNotSupported() {
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLFeatureNotSupportedException("no")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("no", "0A000")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("no", "0AK01")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("Optional feature not implemented", "HYC00")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("Driver not capable", "S1C00")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("absolute failed")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("Communications link failure", "08S01")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("canceled", "57014")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("timeout", "HYT00")));
    }

    // A failure to release the statement savepoint (an Error, or an undeclared checked exception) while a failed CREATE propagates
    // replaced the CREATE failure; it is now attached to it.
    @Test
    void testCreateTableSavepointReleaseErrorStaysSuppressedOnCreateFailure() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(pgConn).releaseSavepoint(spCreate);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
        assertSame(createFailure, thrown.getCause());
        assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(releaseError));
        verify(pgConn, org.mockito.Mockito.atLeastOnce()).rollback(spCreate);
    }

    @Test
    void testCreateTableUndeclaredInterruptedReleaseRestoresInterruptFlag() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
        final InterruptedException interrupted = new InterruptedException("release interrupted");
        doAnswer(inv -> {
            p4SneakyThrow(interrupted);
            return null;
        }).when(pgConn).releaseSavepoint(spCreate);

        try {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown.getCause());
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // The CREATE failed with a runtime exception (the rollbackToProbeSavepoint path): a release Error is attached to it too.
    @Test
    void testCreateTableRuntimeFailureKeepsReleaseErrorSuppressed() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
        final PreparedStatement failingStmt = mock(PreparedStatement.class);
        final IllegalStateException createFailure = new IllegalStateException("driver bug");
        when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failingStmt);
        when(failingStmt.execute()).thenThrow(createFailure);
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(pgConn).releaseSavepoint(spCreate);

        assertSame(createFailure,
                assertThrows(IllegalStateException.class, () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)")));
        assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(releaseError));
        verify(pgConn).rollback(spCreate);
    }

    // After a successful CREATE, a failed release (also an undeclared checked exception) only leaves the savepoint in place.
    @Test
    void testCreateTableSuccessIgnoresQuietReleaseFailures() throws SQLException {
        for (final Throwable releaseFailure : new Throwable[] { new SQLException("release failed"), new java.io.IOException("undeclared"),
                new AbstractMethodError("releaseSavepoint") }) {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
            final PreparedStatement okStmt = mock(PreparedStatement.class);
            when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(okStmt);
            when(okStmt.execute()).thenReturn(false);
            doAnswer(inv -> {
                p4SneakyThrow(releaseFailure);
                return null;
            }).when(pgConn).releaseSavepoint(spCreate);

            assertTrue(JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            verify(pgConn, never()).rollback(spCreate);
        }
    }

    // Without metadata the database can't be identified, as when getMetaData() fails: assume PostgreSQL-like behavior (savepoint).
    @Test
    void testAbortsTransactionOnStatementErrorTreatsNullMetadataAsUnidentified() throws Exception {
        final java.lang.reflect.Method method = JdbcUtil.class.getDeclaredMethod("abortsTransactionOnStatementError", Connection.class);
        method.setAccessible(true);

        final Connection noMetadata = mock(Connection.class);
        when(noMetadata.getMetaData()).thenReturn(null);
        assertTrue((Boolean) method.invoke(null, noMetadata));

        final Connection failingMetadata = mock(Connection.class);
        when(failingMetadata.getMetaData()).thenThrow(new SQLException("closed"));
        assertTrue((Boolean) method.invoke(null, failingMetadata));

        final Connection mysql = mock(Connection.class);
        final DatabaseMetaData mysqlMeta = mock(DatabaseMetaData.class);
        when(mysql.getMetaData()).thenReturn(mysqlMeta);
        when(mysqlMeta.getDatabaseProductName()).thenReturn("MySQL");
        assertFalse((Boolean) method.invoke(null, mysql));

        final Connection pg = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        when(pg.getMetaData()).thenReturn(pgMeta);
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        assertTrue((Boolean) method.invoke(null, pg));
    }

    public static class BatchBeanA {
        private int id;
        private String name;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class BatchBeanB {
        private String name;
        private int id;
        private String extra;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    public static class BatchBeanWithoutName {
        static final AtomicInteger getterCalls = new AtomicInteger();
        private int id;

        public int getId() {
            getterCalls.incrementAndGet();
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    private static BatchBeanA batchBeanA(final int id, final String name) {
        final BatchBeanA bean = new BatchBeanA();
        bean.setId(id);
        bean.setName(name);
        return bean;
    }

    private static BatchBeanB batchBeanB(final int id, final String name) {
        final BatchBeanB bean = new BatchBeanB();
        bean.setId(id);
        bean.setName(name);
        return bean;
    }

    // Batch rows resolve their bean properties once per class (see JdbcUtil.BatchBindingState): rows switching between bean classes
    // and maps must each still bind their own class's properties.
    @Test
    void testBatchUpdateWithBeansOfSeveralClassesAndMaps() throws SQLException {
        final String sql = "INSERT INTO dr_ju_item (id, name) VALUES (:id, :name)";
        final List<Object> rows = new ArrayList<>();
        rows.add(batchBeanA(9101, "a1"));
        rows.add(batchBeanA(9102, "a2"));
        rows.add(batchBeanB(9103, "b1"));
        rows.add(batchBeanA(9104, "a3"));
        rows.add(java.util.Map.of("id", 9105, "name", "m1"));
        rows.add(batchBeanB(9106, "b2"));

        try {
            assertEquals(6, JdbcUtil.executeBatchUpdate(ds, sql, rows, 4));
            assertEquals(Arrays.asList("a1", "a2", "b1", "a3", "m1", "b2"),
                    JdbcUtil.prepareQuery(ds, "SELECT name FROM dr_ju_item WHERE id BETWEEN 9101 AND 9106 ORDER BY id").list(String.class));

            try (Connection conn = ds.getConnection();
                 PreparedStatement stmt = JdbcUtil.prepareBatchStmt(conn, sql,
                         Arrays.asList(batchBeanB(9107, "b3"), batchBeanA(9108, "a4"), batchBeanB(9109, "b4")))) {
                assertEquals(3, Arrays.stream(stmt.executeBatch()).sum());
            }

            assertEquals(Arrays.asList("b3", "a4", "b4"),
                    JdbcUtil.prepareQuery(ds, "SELECT name FROM dr_ju_item WHERE id BETWEEN 9107 AND 9109 ORDER BY id").list(String.class));
        } finally {
            JdbcUtil.executeUpdate(ds, "DELETE FROM dr_ju_item WHERE id BETWEEN 9101 AND 9199");
        }
    }

    // A row of a new class is validated in full before any of its getters runs, also after earlier rows cached another class's plan.
    @Test
    void testBatchUpdateValidatesNewBeanClassBeforeGetters() throws SQLException {
        final String sql = "INSERT INTO dr_ju_item (id, name) VALUES (:id, :name)";
        final BatchBeanWithoutName invalid = new BatchBeanWithoutName();
        invalid.setId(9121);
        BatchBeanWithoutName.getterCalls.set(0);

        try {
            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.executeBatchUpdate(ds, sql, Arrays.asList(batchBeanA(9120, "a"), invalid, batchBeanA(9122, "c"))));
            assertTrue(thrown.getMessage().contains("name"), thrown.getMessage());
            assertEquals(0, BatchBeanWithoutName.getterCalls.get());
            assertEquals(0, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dr_ju_item WHERE id BETWEEN 9120 AND 9122").queryForInt().orElse(-1));
        } finally {
            JdbcUtil.executeUpdate(ds, "DELETE FROM dr_ju_item WHERE id BETWEEN 9120 AND 9199");
        }
    }

    private static Connection p4PostgreSqlConnectionWithMissingTable(final Savepoint spProbe, final Savepoint spCreate, final SQLException createFailure)
            throws SQLException {
        final Connection pgConn = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        final ResultSet notExistsRs = mock(ResultSet.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final PreparedStatement failCreateStmt = mock(PreparedStatement.class);

        when(pgConn.getMetaData()).thenReturn(pgMeta);
        when(pgConn.getAutoCommit()).thenReturn(false);
        when(pgConn.setSavepoint()).thenReturn(spProbe, spCreate);
        when(pgConn.getSchema()).thenReturn("public");
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(pgMeta.getSearchStringEscape()).thenReturn("\\");
        when(notExistsRs.next()).thenReturn(false);
        when(pgMeta.getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(notExistsRs);
        when(pgConn.prepareStatement("SELECT 1 FROM p4_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.execute()).thenThrow(new SQLException("relation \"p4_tbl\" does not exist", "42P01"));
        when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failCreateStmt);
        when(failCreateStmt.execute()).thenThrow(createFailure);

        return pgConn;
    }

    // An Error or undeclared checked exception from rolling back to the statement savepoint escaped from the SQLException handler
    // and replaced the CREATE failure; it is now attached to it, and an InterruptedException re-sets the interrupt flag.
    @Test
    void testCreateTableRollbackFailureStaysSuppressedOnCreateFailure() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
        final LinkageError rollbackError = new LinkageError("rollback failed");
        doThrow(rollbackError).when(pgConn).rollback(spCreate);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
        assertSame(createFailure, thrown.getCause());
        assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(rollbackError));
        verify(pgConn).releaseSavepoint(spCreate);
    }

    @Test
    void testCreateTableUndeclaredInterruptedRollbackRestoresInterruptFlag() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final Savepoint spCreate = mock(Savepoint.class);
        final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
        final InterruptedException interrupted = new InterruptedException("rollback interrupted");
        doAnswer(inv -> {
            p4SneakyThrow(interrupted);
            return null;
        }).when(pgConn).rollback(spCreate);

        try {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown.getCause());
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // The re-check after a failed CREATE suppresses its failure; an undeclared InterruptedException there re-sets the interrupt flag.
    @Test
    void testCreateTableRecheckInterruptedRestoresInterruptFlag() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet notExistsRs = mock(ResultSet.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final PreparedStatement failCreateStmt = mock(PreparedStatement.class);
        final SQLException createFailure = new SQLException("CREATE command denied", "42000");
        final InterruptedException interrupted = new InterruptedException("re-check interrupted");

        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getAutoCommit()).thenReturn(true);
        when(meta.getDatabaseProductName()).thenReturn("MySQL");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(notExistsRs.next()).thenReturn(false);
        when(meta.getTables(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(notExistsRs);
        when(conn.prepareStatement("SELECT 1 FROM p4_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.execute()).thenThrow(new SQLException("Table 'db.p4_tbl' doesn't exist", "42S02", 1146)).thenAnswer(inv -> {
            p4SneakyThrow(interrupted);
            return false;
        });
        when(conn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failCreateStmt);
        when(failCreateStmt.execute()).thenThrow(createFailure);

        try {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(conn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown.getCause());
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted), Arrays.toString(createFailure.getSuppressed()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // As the DatabaseMetaData overload: when the database cannot be identified, assume PostgreSQL-like behavior so the
    // statement stays protected by a savepoint.
    @Test
    void testAbortsTransactionOnStatementErrorAssumesPostgreSqlWhenMetadataFails() throws Exception {
        final java.lang.reflect.Method method = JdbcUtil.class.getDeclaredMethod("abortsTransactionOnStatementError", Connection.class);
        method.setAccessible(true);

        final Connection failing = mock(Connection.class);
        when(failing.getMetaData()).thenThrow(new SQLException("metadata unavailable"));
        assertTrue((Boolean) method.invoke(null, failing));

        final Connection mysql = mock(Connection.class);
        final DatabaseMetaData mysqlMeta = mock(DatabaseMetaData.class);
        when(mysql.getMetaData()).thenReturn(mysqlMeta);
        when(mysqlMeta.getDatabaseProductName()).thenReturn("MySQL");
        assertFalse((Boolean) method.invoke(null, mysql));
    }

    @Test
    void testCustomObjectTypeHandlerOfBeanPropertyIsHonoredInSingleRepeatedAndBatchBinding() throws SQLException {
        // A custom @Type handler declared for Object must keep its conversion: binding by the runtime value's type bypassed it.
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE custom_obj_type (id INT, v VARCHAR(64), w VARCHAR(64))");

            final CustomObjectTypeBean bean = new CustomObjectTypeBean();
            bean.setId(1);
            bean.setV("hello");
            JdbcUtil.executeUpdate(conn, "INSERT INTO custom_obj_type (id, v) VALUES (:id, :v)", bean);

            bean.setId(2);
            bean.setV("again");
            JdbcUtil.executeUpdate(conn, "INSERT INTO custom_obj_type (id, v, w) VALUES (:id, :v, :v)", bean);

            final CustomObjectTypeBean b3 = new CustomObjectTypeBean();
            b3.setId(3);
            b3.setV("batch");
            final CustomObjectTypeBean b4 = new CustomObjectTypeBean();
            b4.setId(4);
            b4.setV("batch2");
            JdbcUtil.executeBatchUpdate(conn, "INSERT INTO custom_obj_type (id, v, w) VALUES (:id, :v, :v)", List.of(b3, b4));

            final List<String> rows = JdbcUtil.prepareQuery(conn, "SELECT v || '|' || COALESCE(w, '') FROM custom_obj_type ORDER BY id")
                    .stream(String.class)
                    .toList();

            assertEquals(List.of("encoded:hello|", "encoded:again|encoded:again", "encoded:batch|encoded:batch", "encoded:batch2|encoded:batch2"), rows);
        }
    }

    public static final class CustomObjectTypeBean {
        static {
            com.landawn.abacus.type.TypeFactory.registerType(new EncodingObjectType());
        }

        private int id;
        private Object v;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        @com.landawn.abacus.annotation.Type(name = "JdbcUtilDeepReviewEncodingObject")
        public Object getV() {
            return v;
        }

        public void setV(final Object v) {
            this.v = v;
        }
    }

    private static final class EncodingObjectType extends com.landawn.abacus.type.AbstractType<Object> {
        EncodingObjectType() {
            super("JdbcUtilDeepReviewEncodingObject");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : "encoded:" + x;
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final Object x) throws SQLException {
            stmt.setString(columnIndex, stringOf(x));
        }
    }

    // ---- createTableIfNotExists / dropTableIfExists: the statement savepoint on PostgreSQL-compatible databases ----

    // A PostgreSQL connection in a transaction on which the table exists (each getTables call reports it).
    private static Connection p5PostgreSqlConnectionWithExistingTable(final String tableName) throws SQLException {
        final Connection pgConn = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        final ResultSet existsRs = mock(ResultSet.class);

        when(pgConn.getMetaData()).thenReturn(pgMeta);
        when(pgConn.getAutoCommit()).thenReturn(false);
        when(pgConn.getSchema()).thenReturn("public");
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(pgMeta.getSearchStringEscape()).thenReturn("\\");
        when(existsRs.next()).thenReturn(true);
        when(existsRs.getString("TABLE_NAME")).thenReturn(tableName);
        when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");
        when(pgMeta.getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(existsRs);

        return pgConn;
    }

    // In a PostgreSQL transaction without a savepoint (the driver refuses one), a DROP failing with "table not found" may have
    // aborted the caller's transaction: it is thrown instead of being answered as a concurrent drop (false).
    @Test
    void testDropTableNotFoundWithoutSavepointInPostgreSqlTransactionThrows() throws SQLException {
        final Connection pgConn = p5PostgreSqlConnectionWithExistingTable("p5_tbl");
        final PreparedStatement dropStmt = mock(PreparedStatement.class);
        final SQLException notFound = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
        when(pgConn.setSavepoint()).thenThrow(new SQLFeatureNotSupportedException("savepoints are not supported", "0A000"));
        when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
        when(dropStmt.execute()).thenThrow(notFound);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
        assertSame(notFound, thrown.getCause());
        assertTrue(thrown.getMessage().contains("Failed to drop table: p5_tbl"), thrown.getMessage());
        assertEquals(0, notFound.getSuppressed().length);
        verify(pgConn, never()).rollback(org.mockito.ArgumentMatchers.any(Savepoint.class));
        verify(pgConn, never()).rollback();

        // In auto-commit mode there is no transaction to abort: the concurrent drop is answered with false.
        when(pgConn.getAutoCommit()).thenReturn(true);
        assertFalse(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
    }

    // With a savepoint whose rollback fails, the transaction may be unusable too: the "table not found" DROP failure is thrown,
    // with the rollback failure attached, and the savepoint is still released.
    @Test
    void testDropTableNotFoundWithFailedSavepointRollbackThrows() throws SQLException {
        final Connection pgConn = p5PostgreSqlConnectionWithExistingTable("p5_tbl");
        final PreparedStatement dropStmt = mock(PreparedStatement.class);
        final Savepoint spDrop = mock(Savepoint.class);
        final SQLException notFound = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
        final SQLException rollbackFailure = new SQLException("connection lost", "08006");
        when(pgConn.setSavepoint()).thenReturn(spDrop);
        doThrow(rollbackFailure).when(pgConn).rollback(spDrop);
        when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
        when(dropStmt.execute()).thenThrow(notFound);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
        assertSame(notFound, thrown.getCause());
        assertArrayEquals(new Throwable[] { rollbackFailure }, notFound.getSuppressed());
        verify(pgConn).releaseSavepoint(spDrop);
    }

    // A DROP failing with an Error, a runtime exception or an undeclared checked exception propagates as itself after the
    // statement savepoint is rolled back and released (rollbackToProbeSavepoint), a rollback failure attached to it.
    @Test
    void testDropTableNonSqlFailureRollsBackToSavepointAndPropagates() throws SQLException {
        for (final Throwable dropFailure : new Throwable[] { new LinkageError("driver linkage"), new IllegalStateException("driver bug"),
                new java.io.IOException("undeclared") }) {
            final Connection pgConn = p5PostgreSqlConnectionWithExistingTable("p5_tbl");
            final PreparedStatement dropStmt = mock(PreparedStatement.class);
            final Savepoint spDrop = mock(Savepoint.class);
            final SQLException rollbackFailure = new SQLException("rollback failed");
            when(pgConn.setSavepoint()).thenReturn(spDrop);
            doThrow(rollbackFailure).when(pgConn).rollback(spDrop);
            when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
            doAnswer(inv -> {
                p4SneakyThrow(dropFailure);
                return null;
            }).when(dropStmt).execute();

            final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
            assertSame(dropFailure, thrown);
            assertTrue(Arrays.asList(dropFailure.getSuppressed()).contains(rollbackFailure), dropFailure.toString());
            verify(pgConn).rollback(spDrop);
            verify(pgConn).releaseSavepoint(spDrop);
        }
    }

    // The same for CREATE: an Error or an undeclared checked exception (the runtime exception is covered above) is rethrown as
    // itself after rolling back to and releasing the statement savepoint, with no concurrent-creation re-check.
    @Test
    void testCreateTableErrorOrUndeclaredCheckedFailureRollsBackToSavepointAndPropagates() throws SQLException {
        for (final Throwable createFailure : new Throwable[] { new LinkageError("driver linkage"), new java.io.IOException("undeclared") }) {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
            final PreparedStatement failingStmt = mock(PreparedStatement.class);
            when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failingStmt);
            doAnswer(inv -> {
                p4SneakyThrow(createFailure);
                return null;
            }).when(failingStmt).execute();
            final DatabaseMetaData pgMeta = pgConn.getMetaData();

            final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown);
            assertEquals(0, createFailure.getSuppressed().length);
            verify(pgConn).rollback(spCreate);
            verify(pgConn).releaseSavepoint(spCreate);
            // Only the existence check before the CREATE read the metadata (p4_tbl and P4_TBL).
            verify(pgMeta, times(2)).getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        }
    }

    // A failed CREATE in a PostgreSQL transaction without a savepoint (the driver refused the CREATE's savepoint) is thrown without
    // the concurrent-creation re-check: the failure may have aborted the transaction, so no further statement runs on it, and a
    // table created concurrently is not answered with false.
    @Test
    void testCreateTableFailureWithoutSavepointInPostgreSqlTransactionThrowsWithoutRecheck() throws SQLException {
        final Savepoint spProbe = mock(Savepoint.class);
        final SQLException alreadyExists = new SQLException("relation \"p4_tbl\" already exists", "42P07");
        final Connection pgConn = p4PostgreSqlConnectionWithMissingTable(spProbe, null, alreadyExists);
        when(pgConn.setSavepoint()).thenReturn(spProbe).thenThrow(new SQLFeatureNotSupportedException("savepoints are not supported", "0A000"));
        final DatabaseMetaData pgMeta = pgConn.getMetaData();
        final ResultSet existsRs = mock(ResultSet.class);
        final ResultSet notExistsRs = mock(ResultSet.class);
        when(existsRs.next()).thenReturn(true);
        when(existsRs.getString("TABLE_NAME")).thenReturn("p4_tbl");
        when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");
        // A re-check after the two distinct spellings of p4_tbl would find the table.
        when(pgMeta.getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(notExistsRs,
                notExistsRs, existsRs);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
        assertSame(alreadyExists, thrown.getCause());
        assertTrue(thrown.getMessage().contains("Failed to create table: p4_tbl"), thrown.getMessage());
        assertEquals(0, alreadyExists.getSuppressed().length);
        verify(pgMeta, times(2)).getTables(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        verify(pgConn, times(2)).setSavepoint();
        verify(pgConn, never()).rollback();
    }

    // The unquoted retry of a quoted DROP that missed the table (identifier quoting enabled, which this build's fixed policy
    // disables, so it is enabled through a static mock): the retry runs under a savepoint of its own on PostgreSQL.
    @Test
    void testDropTableQuotedThenUnquotedRetryUsesRetrySavepoint() throws SQLException {
        // 0: the retry succeeds; 1: the retry also misses the table (dropped concurrently); 2: it misses the table and rolling back
        // to the retry savepoint fails; 3: the retry fails with an Error.
        for (int mode = 0; mode < 4; mode++) {
            final Connection pgConn = p5PostgreSqlConnectionWithExistingTable("p5_tbl");
            final DatabaseMetaData pgMeta = pgConn.getMetaData();
            when(pgMeta.getIdentifierQuoteString()).thenReturn("\"");
            final Savepoint spDrop = mock(Savepoint.class);
            final Savepoint spRetry = mock(Savepoint.class);
            final PreparedStatement quotedStmt = mock(PreparedStatement.class);
            final PreparedStatement retryStmt = mock(PreparedStatement.class);
            final SQLException quotedMiss = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
            final SQLException retryMiss = new SQLException("table \"p5_tbl\" does not exist", "42P01");
            final SQLException retryRollbackFailure = new SQLException("connection lost", "08006");
            final LinkageError retryError = new LinkageError("driver linkage");
            when(pgConn.setSavepoint()).thenReturn(spDrop, spRetry);
            when(pgConn.prepareStatement("DROP TABLE \"p5_tbl\"")).thenReturn(quotedStmt);
            when(quotedStmt.execute()).thenThrow(quotedMiss);
            when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(retryStmt);

            switch (mode) {
                case 0 -> when(retryStmt.execute()).thenReturn(false);
                case 1 -> when(retryStmt.execute()).thenThrow(retryMiss);
                case 2 -> {
                    when(retryStmt.execute()).thenThrow(retryMiss);
                    doThrow(retryRollbackFailure).when(pgConn).rollback(spRetry);
                }
                default -> when(retryStmt.execute()).thenThrow(retryError);
            }

            try (org.mockito.MockedStatic<SqlIdentifierUtil> quoting = org.mockito.Mockito.mockStatic(SqlIdentifierUtil.class,
                    org.mockito.Mockito.CALLS_REAL_METHODS)) {
                quoting.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

                switch (mode) {
                    case 0 -> assertTrue(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                    case 1 -> assertFalse(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                    case 2 -> {
                        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                        assertSame(retryMiss, thrown.getCause());
                        assertArrayEquals(new Throwable[] { retryRollbackFailure }, retryMiss.getSuppressed());
                    }
                    default -> assertSame(retryError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl")));
                }
            }

            final String scenario = "mode " + mode;
            // The quoted DROP's savepoint was rolled back (the miss left the transaction usable) before the retry.
            verify(pgConn, times(1).description(scenario)).rollback(spDrop);
            verify(pgConn, times(1).description(scenario)).releaseSavepoint(spDrop);
            verify(retryStmt, times(1).description(scenario)).execute();
            verify(pgConn, times(mode == 0 ? 0 : 1).description(scenario)).rollback(spRetry);
            verify(pgConn, times(1).description(scenario)).releaseSavepoint(spRetry);
        }
    }
}
