package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * Which {@code Error}s propagate where {@code tableExists}/{@code createTableIfNotExists}/{@code dropTableIfExists} and the
 * search-path lookup answer a statement failure instead of throwing it: only one from restoring the transaction (the savepoint
 * release), not one attached to the failure before (closing the failed statement), as in 4.10.0. And a
 * {@link VirtualMachineError} of {@code createTableIfNotExists}'s re-check after a failed {@code CREATE} propagates.
 */
class JdbcUtilAnsweredFailureErrorScopeTest extends JdbcUtilTestSupport {

    private static SQLException tableNotFound() {
        return new SQLException("relation \"users\" does not exist", "42P01");
    }

    private Savepoint postgreSqlInTransaction() throws SQLException {
        final Savepoint savepoint = mock(Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        return savepoint;
    }

    // ---- tableExists

    // 4.10.0 answered false: the statement-close Error is attached to the "table not found" failure by runExecute and
    // discarded with it. 4.10.1 development rethrew every suppressed Error, on every database.
    @Test
    void tableExistsAnswersFalseDespiteStatementCloseErrorOnMySql() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("Table 'db.users' doesn't exist", "42S02", 1146));
        doThrow(new LinkageError("close failed")).when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        verify(mockPreparedStatement).close();
    }

    @Test
    void tableExistsAnswersFalseDespiteStatementCloseErrorOnPostgreSqlInTransaction() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound());
        doThrow(new LinkageError("close failed")).when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // The release Error (a restore failure) still propagates, also when a close Error was attached before it.
    @Test
    void tableExistsRethrowsReleaseErrorNotStatementCloseError() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final LinkageError closeError = new LinkageError("close failed");
        doThrow(closeError).when(mockPreparedStatement).close();
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertTrue(Arrays.asList(probeFailure.getSuppressed()).containsAll(Arrays.asList(closeError, releaseError)));
    }

    // An AbstractMethodError of the release (a driver without releaseSavepoint) is still ignored.
    @Test
    void tableExistsIgnoresAbstractMethodErrorOfRelease() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound());
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(savepoint);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
    }

    // ---- getSearchPathSchemas (through tableExists of a delimited name)

    // try-with-resources attaches the statement-close Error to the query failure; the search path falls back to the current
    // schema as in 4.10.0.
    @Test
    void searchPathFallsBackDespiteStatementCloseErrorOnH2() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockConnection.getSchema()).thenReturn("PUBLIC");
        final Statement searchPathStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery(org.mockito.ArgumentMatchers.anyString())).thenThrow(new SQLException("no session state"));
        doThrow(new LinkageError("close failed")).when(searchPathStatement).close();

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
        verify(searchPathStatement).close();
    }

    @Test
    void searchPathFallsBackDespiteStatementCloseErrorOnPostgreSql() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockConnection.getSchema()).thenReturn("current");
        final Statement searchPathStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(new SQLException("search path unavailable"));
        doThrow(new LinkageError("close failed")).when(searchPathStatement).close();

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void searchPathRethrowsReleaseErrorOnPostgreSql() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockConnection.getSchema()).thenReturn("current");
        final Statement searchPathStatement = mock(Statement.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(new SQLException("search path unavailable"));
        doThrow(new LinkageError("close failed")).when(searchPathStatement).close();
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
    }

    // ---- dropTableIfExists

    @Test
    void dropTableIfExistsAnswersFalseDespiteStatementCloseErrorOfConcurrentlyFailedDrop() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        // 1: the existence probe succeeds, 2: the DROP finds no table (dropped concurrently)
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(tableNotFound());
        doNothing().doThrow(new LinkageError("close failed")).when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        verify(mockConnection).rollback(savepoint);
    }

    // ---- createTableIfNotExists

    @Test
    void createTableIfNotExistsAnswersFalseDespiteStatementCloseErrorWhenCreatedConcurrently() throws SQLException {
        postgreSqlInTransaction();
        // 1: the probe finds no table, 2: the CREATE fails (created concurrently), 3: the re-check probe finds it
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), new SQLException("relation \"users\" already exists", "42P07")).thenReturn(false);
        doNothing().doThrow(new LinkageError("close failed")).doNothing().when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        verify(mockPreparedStatement, times(3)).close();
    }

    // 4.10.0 caught only a RuntimeException of the re-check; 4.10.1 development widened it to Throwable, which made a
    // StackOverflowError/OutOfMemoryError a suppressed detail of the CREATE failure.
    @Test
    void createTableIfNotExistsPropagatesStackOverflowErrorOfRecheck() throws SQLException {
        final SQLException createFailure = new SQLException("Table 'users' already exists", "42S01", 1050);
        final StackOverflowError recheckFailure = new StackOverflowError("recheck");
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("Table 'db.users' doesn't exist", "42S02", 1146), createFailure, recheckFailure);

        assertSame(recheckFailure,
                assertThrows(StackOverflowError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)")));
        assertTrue(Arrays.asList(recheckFailure.getSuppressed()).contains(createFailure));
    }

    @Test
    void createTableIfNotExistsPropagatesOutOfMemoryErrorOfRecheckOnPostgreSql() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException createFailure = new SQLException("relation \"users\" already exists", "42P07");
        final OutOfMemoryError recheckFailure = new OutOfMemoryError("recheck");
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), createFailure, recheckFailure);

        assertSame(recheckFailure,
                assertThrows(OutOfMemoryError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)")));
        assertTrue(Arrays.asList(recheckFailure.getSuppressed()).contains(createFailure));
        // every probe/CREATE savepoint was rolled back: the first probe, the CREATE, the re-check
        verify(mockConnection, times(3)).rollback(savepoint);
    }

    // Any other Error of the re-check stays a suppressed detail of the CREATE failure.
    @Test
    void createTableIfNotExistsKeepsLinkageErrorOfRecheckSuppressed() throws SQLException {
        final SQLException createFailure = new SQLException("Table 'users' already exists", "42S01", 1050);
        final LinkageError recheckFailure = new LinkageError("recheck");
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("Table 'db.users' doesn't exist", "42S02", 1146), createFailure, recheckFailure);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        assertSame(createFailure, thrown.getCause());
        assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(recheckFailure));
    }
}
