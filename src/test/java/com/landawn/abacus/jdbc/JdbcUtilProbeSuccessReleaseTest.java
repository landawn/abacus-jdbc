package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.ObjIteratorEx;

/**
 * Probe savepoints of {@code tableExists}/{@code createTableIfNotExists}/{@code dropTableIfExists} and the search-path query:
 * a release failure after a successful statement never rolls back to the savepoint (it used to undo a successful CREATE/DROP),
 * and an {@link AbstractMethodError} of a driver without savepoint release is ignored also where a statement failure is
 * answered. Also the {@link JdbcUtil#streamsMySqlResults(ObjIteratorEx)} decision.
 */
class JdbcUtilProbeSuccessReleaseTest extends JdbcUtilTestSupport {

    private Savepoint probeSavepoint;
    private Savepoint statementSavepoint;

    @BeforeEach
    void usePostgreSqlInTransaction() throws SQLException {
        probeSavepoint = mock(Savepoint.class);
        statementSavepoint = mock(Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, statementSavepoint);
    }

    // ---- an Error of the release after a successful statement: propagates, no rollback to the savepoint

    @Test
    void tableExistsDoesNotRollBackSuccessfulProbeWhenReleaseFailsWithError() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(false);
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(probeSavepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
        verify(mockConnection).releaseSavepoint(probeSavepoint);
    }

    @Test
    void createTableIfNotExistsDoesNotRollBackSuccessfulCreateWhenReleaseFailsWithError() throws SQLException {
        // 1: the existence probe fails (table missing), 2: the CREATE succeeds
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01")).thenReturn(false);
        final LinkageError releaseError = new LinkageError("release failed");
        doNothing().when(mockConnection).releaseSavepoint(probeSavepoint);
        doThrow(releaseError).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertSame(releaseError,
                assertThrows(LinkageError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)")));
        verify(mockConnection).rollback(probeSavepoint);
        verify(mockConnection, never()).rollback(statementSavepoint);
        verify(mockConnection).releaseSavepoint(statementSavepoint);
    }

    @Test
    void createTableIfNotExistsReturnsTrueWhenReleaseFailsQuietly() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01")).thenReturn(false);
        doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        verify(mockConnection, never()).rollback(statementSavepoint);
    }

    @Test
    void dropTableIfExistsDoesNotRollBackSuccessfulDropWhenReleaseFailsWithError() throws SQLException {
        // 1: the existence probe succeeds, 2: the DROP succeeds
        when(mockPreparedStatement.execute()).thenReturn(false);
        final LinkageError releaseError = new LinkageError("release failed");
        doNothing().when(mockConnection).releaseSavepoint(probeSavepoint);
        doThrow(releaseError).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
        verify(mockConnection).releaseSavepoint(statementSavepoint);
    }

    @Test
    void dropTableIfExistsReturnsTrueWhenReleaseFailsQuietly() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(false);
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    // A failed DROP still rolls back to its savepoint.
    @Test
    void dropTableIfExistsStillRollsBackFailedDrop() throws SQLException {
        final SQLException dropFailure = new SQLException("permission denied", "42501");
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(dropFailure);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users"));
        assertSame(dropFailure, thrown.getCause());
        verify(mockConnection).rollback(statementSavepoint);
        verify(mockConnection).releaseSavepoint(statementSavepoint);
    }

    @Test
    void searchPathQueryIsNotRolledBackWhenReleaseFailsWithError() throws SQLException {
        final Statement searchPathStatement = mock(Statement.class);
        final ResultSet searchPathRows = mock(ResultSet.class);
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
        when(searchPathRows.next()).thenReturn(false);
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(probeSavepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
        verify(searchPathRows).close();
        verify(searchPathStatement).close();
    }

    // ---- AbstractMethodError of the release where a statement failure is answered: ignored as on the success path

    @Test
    void tableExistsAnswersFalseWhenReleaseOfAnsweredProbeFailsWithAbstractMethodError() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(any());

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        verify(mockConnection).rollback(probeSavepoint);
    }

    @Test
    void createTableIfNotExistsAnswersFalseWhenCreatedConcurrentlyAndReleaseFailsWithAbstractMethodError() throws SQLException {
        final Savepoint recheckSavepoint = mock(Savepoint.class);
        when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, statementSavepoint, recheckSavepoint);
        // 1: the probe (missing), 2: the CREATE (created concurrently), 3: the re-check probe (exists)
        when(mockPreparedStatement.execute())
                .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                .thenReturn(false);
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        verify(mockConnection).rollback(statementSavepoint);
        verify(mockConnection, times(3)).releaseSavepoint(any());
    }

    @Test
    void dropTableIfExistsAnswersFalseWhenDroppedConcurrentlyAndReleaseFailsWithAbstractMethodError() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        verify(mockConnection).rollback(statementSavepoint);
    }

    // Another Error of the release of an answered failure still propagates.
    @Test
    void tableExistsStillRethrowsOtherReleaseErrorOfAnsweredProbeFailure() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        final NoSuchMethodError releaseError = new NoSuchMethodError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(any());

        assertSame(releaseError, assertThrows(NoSuchMethodError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
    }

    // A thrown statement failure keeps the AbstractMethodError attached as suppressed.
    @Test
    void tableExistsKeepsAbstractMethodErrorSuppressedOnThrownProbeFailure() throws SQLException {
        final SQLException probeFailure = new SQLException("permission denied for table users", "42501");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final AbstractMethodError releaseError = new AbstractMethodError("releaseSavepoint");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(any());

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users"));
        assertSame(probeFailure, thrown.getCause());
        assertTrue(Arrays.asList(probeFailure.getSuppressed()).contains(releaseError));
    }

    // ---- streamsMySqlResults(ObjIteratorEx)

    @Test
    void streamsMySqlResultsIsFalseForAnotherIterator() {
        assertFalse(JdbcUtil.streamsMySqlResults(ObjIteratorEx.empty()));
        assertFalse(JdbcUtil.streamsMySqlResults(null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL Connector/J", "MySQL Connector Java" })
    void streamsMySqlResultsIsTrueForConnectorJStreamingStatement(final String driverName) throws SQLException {
        final Statement statement = streamingStatement(driverName);
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, false);

        assertTrue(JdbcUtil.streamsMySqlResults(iterator));
        // Detected once and cached.
        assertTrue(JdbcUtil.streamsMySqlResults(iterator));
        verify(statement, times(1)).getFetchSize();
    }

    @Test
    void streamsMySqlResultsIsFalseWithoutTheStreamingFetchSize() throws SQLException {
        final Statement statement = streamingStatement("MySQL Connector/J");
        when(statement.getFetchSize()).thenReturn(0);

        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(statement, false)));
    }

    @Test
    void streamsMySqlResultsIsFalseForScrollableOrUpdatableStatement() throws SQLException {
        final Statement scrollable = streamingStatement("MySQL Connector/J");
        when(scrollable.getResultSetType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(scrollable, false)));

        final Statement updatable = streamingStatement("MySQL Connector/J");
        when(updatable.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_UPDATABLE);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(updatable, false)));
    }

    @Test
    void streamsMySqlResultsIsFalseForAnotherDriverOrUnidentifiedDriver() throws SQLException {
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(streamingStatement("MariaDB Connector/J"), false)));
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(streamingStatement(null), false)));

        final Statement noConnection = streamingStatement("MySQL Connector/J");
        when(noConnection.getConnection()).thenReturn(null);
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(noConnection, false)));

        final Statement failingMetadata = streamingStatement("MySQL Connector/J");
        when(failingMetadata.getConnection().getMetaData()).thenThrow(new SQLException("closed"));
        assertFalse(JdbcUtil.streamsMySqlResults(JdbcUtil.iterateAllResultSets(failingMetadata, false)));
    }

    private static Statement streamingStatement(final String driverName) throws SQLException {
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
}
