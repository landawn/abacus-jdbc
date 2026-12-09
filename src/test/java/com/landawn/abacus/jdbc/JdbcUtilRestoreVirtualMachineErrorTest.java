package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * A {@link VirtualMachineError} thrown while {@code tableExists}/{@code createTableIfNotExists}/{@code dropTableIfExists} restore
 * a PostgreSQL transaction after a failed statement (rolling back to or releasing the savepoint, reading the auto-commit mode)
 * propagates with the statement failure suppressed, as one of {@code createTableIfNotExists}' re-check does. Before, it became a
 * suppressed detail of the statement failure (thrown as {@link UncheckedSQLException}). Other errors stay suppressed.
 */
class JdbcUtilRestoreVirtualMachineErrorTest extends JdbcUtilTestSupport {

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

    private static void assertSuppresses(final Throwable thrown, final Throwable suppressed) {
        assertTrue(Arrays.asList(thrown.getSuppressed()).contains(suppressed), () -> thrown + " does not suppress " + suppressed);
    }

    @Test
    void tableExistsPropagatesOutOfMemoryErrorOfRollback() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final OutOfMemoryError rollbackError = new OutOfMemoryError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(savepoint);

        assertSame(rollbackError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(rollbackError, probeFailure);
        // no release after an OutOfMemoryError of the rollback
        verify(mockConnection, never()).releaseSavepoint(savepoint);
    }

    @Test
    void tableExistsPropagatesStackOverflowErrorOfReleaseWithProbeFailureSuppressed() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final StackOverflowError releaseError = new StackOverflowError("release");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(StackOverflowError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(releaseError, probeFailure);
        verify(mockConnection).rollback(savepoint);
    }

    // Without a savepoint (setSavepoint refused), the auto-commit read decides whether the transaction is usable.
    @Test
    void tableExistsPropagatesOutOfMemoryErrorOfAutoCommitRead() throws SQLException {
        postgreSqlInTransaction();
        final OutOfMemoryError autoCommitError = new OutOfMemoryError("getAutoCommit");
        // 1: setSavepointForTableProbe (in a transaction), 2: isTransactionUsableAfterFailure
        when(mockConnection.getAutoCommit()).thenReturn(false).thenThrow(autoCommitError);
        when(mockConnection.setSavepoint()).thenThrow(new SQLException("savepoints unsupported"));
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);

        assertSame(autoCommitError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(autoCommitError, probeFailure);
    }

    // A probe failure other than an SQLException is rolled back by rollbackToProbeSavepoint.
    @Test
    void tableExistsPropagatesOutOfMemoryErrorOfRollbackAfterRuntimeProbeFailure() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final IllegalStateException probeFailure = new IllegalStateException("driver bug");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final OutOfMemoryError rollbackError = new OutOfMemoryError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(savepoint);

        assertSame(rollbackError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(rollbackError, probeFailure);
    }

    // A VirtualMachineError of the probe itself stays primary over one of the rollback.
    @Test
    void tableExistsKeepsVirtualMachineErrorOfProbePrimary() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final OutOfMemoryError probeFailure = new OutOfMemoryError("probe");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final StackOverflowError rollbackError = new StackOverflowError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(savepoint);

        assertSame(probeFailure, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(probeFailure, rollbackError);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // Another Error of the rollback is still a suppressed detail of the probe failure.
    @Test
    void tableExistsKeepsLinkageErrorOfRollbackSuppressed() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final LinkageError rollbackError = new LinkageError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(savepoint);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users"));
        assertSame(probeFailure, thrown.getCause());
        assertSuppresses(probeFailure, rollbackError);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void createTableIfNotExistsPropagatesOutOfMemoryErrorOfRollback() throws SQLException {
        final Savepoint probeSavepoint = mock(Savepoint.class);
        final Savepoint createSavepoint = mock(Savepoint.class);
        postgreSqlInTransaction();
        when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, createSavepoint);
        final SQLException createFailure = new SQLException("syntax error", "42601");
        // 1: the probe finds no table, 2: the CREATE fails
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), createFailure);
        final OutOfMemoryError rollbackError = new OutOfMemoryError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(createSavepoint);

        assertSame(rollbackError,
                assertThrows(OutOfMemoryError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)")));
        assertSuppresses(rollbackError, createFailure);
    }

    @Test
    void dropTableIfExistsPropagatesStackOverflowErrorOfRelease() throws SQLException {
        final Savepoint probeSavepoint = mock(Savepoint.class);
        final Savepoint dropSavepoint = mock(Savepoint.class);
        postgreSqlInTransaction();
        when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, dropSavepoint);
        final SQLException dropFailure = new SQLException("permission denied", "42501");
        // 1: the existence probe succeeds, 2: the DROP fails
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(dropFailure);
        final StackOverflowError releaseError = new StackOverflowError("release");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(dropSavepoint);

        assertSame(releaseError, assertThrows(StackOverflowError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
        assertSuppresses(releaseError, dropFailure);
        verify(mockConnection).rollback(dropSavepoint);
    }
}
