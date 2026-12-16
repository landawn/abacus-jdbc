package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.exception.UncheckedSQLException;

class JdbcUtilResultCleanupFailureTest extends JdbcUtilTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "log", "parameters", "batch", "largeBatch" })
    void failedExecutionStillReportsFatalCleanupWithoutLookingForResults(final String step) throws SQLException {
        final SQLException failure = new SQLException("execution failed");
        final InternalError fatal = new InternalError(step);
        when(mockPreparedStatement.getUpdateCount()).thenReturn(-1);

        if (step.equals("log") || step.equals("parameters")) {
            when(mockPreparedStatement.execute()).thenThrow(failure);
            if (step.equals("log")) {
                JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    throw fatal;
                });
            } else {
                doThrow(fatal).when(mockPreparedStatement).clearParameters();
            }
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.execute(mockPreparedStatement, true)));
            verify(mockPreparedStatement).clearParameters();
        } else {
            doThrow(fatal).when(mockPreparedStatement).clearBatch();
            if (step.equals("batch")) {
                when(mockPreparedStatement.executeBatch()).thenThrow(failure);
                assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeBatch(mockPreparedStatement)));
            } else {
                when(mockPreparedStatement.executeLargeBatch()).thenThrow(failure);
                assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeLargeBatch(mockPreparedStatement)));
            }
            verify(mockPreparedStatement).clearBatch();
        }

        assertArrayEquals(new Throwable[] { failure }, fatal.getSuppressed());
        verify(mockPreparedStatement, never()).getResultSet();
        verify(mockPreparedStatement, never()).getUpdateCount();
        verify(mockPreparedStatement, never()).getMoreResults();
        verify(mockPreparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void fatalUndeliveredCursorCloseTakesPrecedenceAndCompletesCleanup(final boolean query) throws SQLException {
        final AssertionError diagnostic = new AssertionError("logging failed");
        final InternalError fatal = new InternalError("cursor close");
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            throw diagnostic;
        });
        when(mockPreparedStatement.execute()).thenReturn(true);
        when(mockPreparedStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockPreparedStatement.getUpdateCount()).thenReturn(-1);
        doThrow(fatal).when(mockResultSet).close();

        if (query) {
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeQuery(mockPreparedStatement)));
        } else {
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.execute(mockPreparedStatement, true)));
            verify(mockPreparedStatement).getMoreResults();
        }
        assertArrayEquals(new Throwable[] { diagnostic }, fatal.getSuppressed());
        verify(mockResultSet).close();
        verify(mockPreparedStatement).clearParameters();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    void quietCloseFinishesAllResourcesAndPreservesTheFirstVmError() throws SQLException {
        final LinkageError cursor = new LinkageError("result set");
        final InternalError statement = new InternalError("statement");
        final InternalError connection = new InternalError("connection");
        doThrow(cursor).when(mockResultSet).close();
        doThrow(statement).when(mockStatement).close();
        doThrow(connection).when(mockConnection).close();

        assertSame(statement, assertThrows(InternalError.class, () -> JdbcUtil.closeQuietly(mockResultSet, mockStatement, mockConnection)));
        assertArrayEquals(new Throwable[] { cursor, connection }, statement.getSuppressed());
        verify(mockConnection).close();
    }

    @Test
    void explicitClosePreservesTheFirstVmErrorAndStillClosesTheConnection() throws SQLException {
        final SQLException cursor = new SQLException("result set");
        final InternalError statement = new InternalError("statement");
        final InternalError connection = new InternalError("connection");
        doThrow(cursor).when(mockResultSet).close();
        doThrow(statement).when(mockStatement).close();
        doThrow(connection).when(mockConnection).close();

        assertSame(statement, assertThrows(InternalError.class, () -> JdbcUtil.close(mockResultSet, mockStatement, mockConnection)));
        assertArrayEquals(new Throwable[] { cursor, connection }, statement.getSuppressed());
        verify(mockConnection).close();
    }

    @Test
    void failedStatementLookupDoesNotHideFatalCursorClose() throws SQLException {
        final SQLException lookup = new SQLException("statement lookup");
        final InternalError close = new InternalError("cursor close");
        when(mockResultSet.getStatement()).thenThrow(lookup);
        doThrow(close).when(mockResultSet).close();

        assertSame(close, assertThrows(InternalError.class, () -> JdbcUtil.close(mockResultSet, true)));
        assertArrayEquals(new Throwable[] { lookup }, close.getSuppressed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedLobReadDoesNotHideFatalFree(final boolean binary) throws SQLException {
        final SQLException failure = new SQLException("cannot read length");
        final InternalError fatal = new InternalError("cannot release locator");
        if (binary) {
            when(mockBlob.length()).thenThrow(failure);
            doThrow(fatal).when(mockBlob).free();
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.blobToString(mockBlob)));
        } else {
            when(mockClob.length()).thenThrow(failure);
            doThrow(fatal).when(mockClob).free();
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.clobToString(mockClob)));
        }
        assertArrayEquals(new Throwable[] { failure }, fatal.getSuppressed());
    }

    @Test
    void batchRollbackFailureTakesPrecedenceBeforeStatementClose() throws SQLException {
        final SQLException failure = new SQLException("batch");
        final InternalError fatal = new InternalError("rollback");
        final LinkageError close = new LinkageError("statement");
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockPreparedStatement.executeBatch()).thenThrow(failure);
        doThrow(fatal).when(mockConnection).rollback();
        doThrow(close).when(mockPreparedStatement).close();

        assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeBatchUpdate(mockConnection, "INSERT INTO t VALUES (?)", List.of(1, 2))));
        assertArrayEquals(new Throwable[] { failure, close }, fatal.getSuppressed());
        verify(mockConnection, never()).setAutoCommit(true);
        verify(mockPreparedStatement).close();
    }

    @Test
    void discardRemainingResults_propagatesTheLastCloseErrorAfterReadingToTheEnd() throws SQLException {
        final LinkageError failure = new LinkageError("last cursor");
        when(mockStatement.getMoreResults()).thenReturn(true, false);
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getUpdateCount()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, false);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.discardRemainingResults(mockStatement, true, null)));
        verify(mockResultSet, times(2)).next();
        verify(mockResultSet).close();
    }

    // Spring binds a holder at every proxy layer. After an aborted local transaction the next query must get a
    // working connection even while the enclosing SUPPORTS scope is still synchronizing those holders.
    @Tag("integration")
    @Test
    void abortedConnectionIsDiscardedThroughNestedSpringProxies() throws SQLException {
        try (Connection first = DriverManager.getConnection("jdbc:h2:mem:");
             Connection second = DriverManager.getConnection("jdbc:h2:mem:")) {
            final Connection failing = mock(Connection.class, delegatesTo(first));
            doThrow(new SQLException("rollback failed")).when(failing).rollback();
            doAnswer(invocation -> {
                first.close(); // H2's abort() itself leaves the connection open.
                return null;
            }).when(failing).abort(any());
            when(mockDataSource.getConnection()).thenReturn(failing, second);

            final DataSource nested = new TransactionAwareDataSourceProxy(new TransactionAwareDataSourceProxy(mockDataSource));
            final TransactionTemplate supports = new TransactionTemplate(new DataSourceTransactionManager(mockDataSource));
            supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);

            supports.executeWithoutResult(status -> {
                final SqlTransaction transaction = JdbcUtil.beginTransaction(nested);
                assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);
                assertTrue(assertDoesNotThrow(first::isClosed));
                assertEquals(1, assertDoesNotThrow(() -> JdbcUtil.prepareQuery(nested, "SELECT 1").queryForInt().orElseThrow()));
                assertFalse(assertDoesNotThrow(second::isClosed));
            });

            verify(mockDataSource, times(2)).getConnection();
            assertTrue(second.isClosed());
        }
    }

    private CallableQuery streamedQuery() throws SQLException {
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(mockCallableStatement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(mockCallableStatement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(mockCallableStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.getDriverName()).thenReturn("MySQL Connector/J");
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, false);
        return JdbcUtil.prepareCallableQuery(mockConnection, "{call read_rows()}");
    }

    // After getMoreResults() reports the end, the driver's close only restores the session. As on an early close,
    // a wrapper's runtime failure there must not discard the completed results.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void completedStreamingReadSurvivesFinalCleanupFailure(final boolean interrupted) throws SQLException {
        final Exception closeFailure = interrupted ? new InterruptedException("interrupted") : new IllegalStateException("closed cursor");
        doAnswer(invocation -> {
            throw closeFailure;
        }).when(mockResultSet).close();

        try (CallableQuery query = streamedQuery()) {
            assertEquals(List.of(true), query.queryAllResultSets(ResultSet::next));
            assertEquals(interrupted, Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(mockCallableStatement).getMoreResults();
        verify(mockResultSet).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void completedStreamingReadStillPropagatesFinalCloseError() throws SQLException {
        final LinkageError failure = new LinkageError("driver unavailable");
        doThrow(failure).when(mockResultSet).close();
        try (CallableQuery query = streamedQuery()) {
            assertSame(failure, assertThrows(LinkageError.class, () -> query.queryAllResultSets(ResultSet::next)));
        }
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
    }

    private Savepoint postgresSearchPath(final Array array) throws SQLException {
        final Savepoint savepoint = mock(Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getArray(1)).thenReturn(array);
        return savepoint;
    }

    @Test
    void repeatedSchemaDecoderErrorStillPropagatesAfterCleanupAndRollback() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final LinkageError failure = new LinkageError("driver decoder failed");
        when(array.getArray()).thenThrow(failure);
        doThrow(failure).when(mockResultSet).close();
        doThrow(failure).when(mockStatement).close();

        // A self-suppression exception would turn this Error into a recoverable search-path miss.
        assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
        assertEquals(0, failure.getSuppressed().length);
        verify(array).free();
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void nonH2LookupSkipsOptionalH2CaseMetadata() throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("Other");
        when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenThrow(new AbstractMethodError());
        when(mockDatabaseMetaData.getTables(null, "current", "Some Table", null)).thenReturn(mockResultSet);
        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
        verify(mockDatabaseMetaData, org.mockito.Mockito.never()).storesMixedCaseQuotedIdentifiers();
    }

    @ParameterizedTest
    @ValueSource(strings = { "tables", "columns", "h2Names", "h2SearchPath" })
    void metadataReusingItsReadFailureOnCloseKeepsTheOriginalFailure(final String operation) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        final boolean h2 = operation.startsWith("h2");
        if (h2) {
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
            when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        }
        switch (operation) {
            case "tables" -> when(mockDatabaseMetaData.getTables(null, "current", "Some Table", null)).thenReturn(mockResultSet);
            case "columns" -> when(mockDatabaseMetaData.getColumns(null, "current", "Some Table", null)).thenReturn(mockResultSet);
            case "h2Names" -> when(mockDatabaseMetaData.getTables(null, "current", null, null)).thenReturn(mockResultSet);
            case "h2SearchPath" -> {
                when(mockConnection.createStatement()).thenReturn(mockStatement);
                when(mockStatement.executeQuery(org.mockito.ArgumentMatchers.contains("SESSION_STATE"))).thenReturn(mockResultSet);
            }
            default -> throw new AssertionError(operation);
        }
        final LinkageError failure = new LinkageError(operation);
        when(mockResultSet.next()).thenThrow(failure);
        doThrow(failure).when(mockResultSet).close();
        assertSame(failure, assertThrows(LinkageError.class, () -> {
            if (operation.equals("columns")) {
                JdbcUtil.getColumnNames(mockConnection, "\"Some Table\"");
            } else {
                JdbcUtil.tableExists(mockConnection, "\"Some Table\"");
            }
        }));
        verify(mockResultSet).close();
        if (operation.equals("h2SearchPath")) {
            verify(mockStatement).close();
        }
    }

    @Test
    void failedSchemaReadStillFallsBackWhenFreeAlsoFails() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final SQLException readFailure = new SQLException("schema array unavailable");
        final LinkageError freeFailure = new LinkageError("driver unavailable");
        when(array.getArray()).thenThrow(readFailure);
        doThrow(freeFailure).when(array).free();

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));

        assertArrayEquals(new Throwable[] { freeFailure }, readFailure.getSuppressed());
        verify(array).free();
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).close();
    }

    @Test
    void interruptedFreeKeepsReadFailureAndRestoresInterrupt() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final LinkageError readFailure = new LinkageError("decoder unavailable");
        final InterruptedException freeFailure = new InterruptedException("free interrupted");
        when(array.getArray()).thenThrow(readFailure);
        doAnswer(invocation -> {
            throw freeFailure;
        }).when(array).free();

        try {
            assertSame(readFailure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(new Throwable[] { freeFailure }, readFailure.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void vmErrorWhileFreeingSchemaArrayStillPropagatesAfterRollback() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final SQLException readFailure = new SQLException("schema array unavailable");
        final StackOverflowError freeFailure = new StackOverflowError("array cleanup");
        when(array.getArray()).thenThrow(readFailure);
        doThrow(freeFailure).when(array).free();

        assertSame(freeFailure, assertThrows(StackOverflowError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
        assertArrayEquals(new Throwable[] { readFailure }, freeFailure.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }
}
