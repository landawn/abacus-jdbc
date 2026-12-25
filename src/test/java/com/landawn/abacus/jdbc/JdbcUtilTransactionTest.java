package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Throwables;

class JdbcUtilTransactionTest extends JdbcUtilTestSupport {

    @Test
    void callAsync_rejectsTransactionConnectionBeforeSubmittingTheTask() throws SQLException {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        final Executor executor = mock(Executor.class);
        final SqlTransaction transaction = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);
        try {
            final PreparedQuery query = JdbcUtil.prepareQuery(mockDataSource, "SELECT id FROM account");
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> query.callAsync(q -> q.queryForInt(), executor));

            assertTrue(failure.getMessage().contains(transaction.id()));
            verifyNoInteractions(executor);
            verify(mockPreparedStatement).close();
            verify(mockConnection, never()).close();
            assertTrue(transaction.isActive());
        } finally {
            transaction.rollbackIfNotCommitted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void stream_rechecksTransactionWhenConsumptionStarts(final boolean commitBeforeRead) throws SQLException {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getInt(1)).thenReturn(12);
        final SqlTransaction transaction = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);
        try (var rows = JdbcUtil.prepareQuery(mockDataSource, "SELECT id FROM account").stream(rs -> rs.getInt(1))) {
            verify(mockPreparedStatement, never()).executeQuery();
            if (commitBeforeRead) {
                transaction.commit();
                final IllegalStateException failure = assertThrows(IllegalStateException.class, rows::toList);
                assertTrue(failure.getMessage().contains("completed"));
                verify(mockPreparedStatement, never()).executeQuery();
            } else {
                assertEquals(List.of(12), rows.toList());
                verify(mockResultSet).close();
                verify(mockConnection, never()).close();
            }
        } finally {
            transaction.rollbackIfNotCommitted();
        }
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void tableExists_dataSourceProbe_releasesTheBorrowedConnection() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(true);

        assertTrue(JdbcUtil.tableExists(mockDataSource, "present_tbl"));

        verify(mockDataSource).getConnection();
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void dataSourceOperations_insideTransaction_shareOneConnectionAndLeaveTheDecisionToTheCaller(final boolean large) throws SQLException {
        final String select = "SELECT id FROM account WHERE id = ?";
        final String update = "UPDATE account SET score = ?";
        final String insert = "INSERT INTO account(id) VALUES (?)";
        final PreparedStatement updateStatement = mock(PreparedStatement.class);
        final PreparedStatement batchStatement = mock(PreparedStatement.class);
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockConnection.prepareStatement(update)).thenReturn(updateStatement);
        when(mockConnection.prepareStatement(insert)).thenReturn(batchStatement);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        when(batchStatement.executeBatch()).thenReturn(new int[] { 1 });
        when(batchStatement.executeLargeBatch()).thenReturn(new long[] { 1 });
        final SqlTransaction transaction = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);
        try {
            assertEquals(List.of(7), JdbcUtil.executeQuery(mockDataSource, select, 7).getColumn(0));
            assertFalse(JdbcUtil.execute(mockDataSource, update, 5));
            final List<Object[]> oneRow = List.<Object[]> of(new Object[] { 9 });
            assertEquals(1L,
                    large ? JdbcUtil.executeLargeBatchUpdate(mockDataSource, insert, oneRow) : JdbcUtil.executeBatchUpdate(mockDataSource, insert, oneRow));

            verify(mockPreparedStatement).setInt(1, 7);
            verify(updateStatement).setInt(1, 5);
            verify(batchStatement).setInt(1, 9);
            verify(batchStatement).addBatch();
            verify(mockResultSet).close();
            verify(mockPreparedStatement).close();
            verify(updateStatement).close();
            verify(batchStatement).close();
            verify(mockDataSource).getConnection();
            verify(mockConnection, never()).close();
            verify(mockConnection, never()).commit();
            assertTrue(transaction.isActive());
        } finally {
            transaction.rollbackIfNotCommitted();
        }
        verify(mockConnection).rollback();
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void runWithTableProbeSavepoint_rechecksAutoCommitWhenTheFirstReadFails(final boolean checked) throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenThrow(checked ? new SQLException("auto-commit") : new IllegalStateException("driver")).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);

        assertEquals("metadata", JdbcUtil.runWithTableProbeSavepoint(mockConnection, () -> "metadata"));

        verify(mockConnection, times(2)).getAutoCommit();
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).rollback(savepoint);
    }

    @Test
    void runWithTableProbeSavepoint_guardsPostgreSqlAndSkipsNonPostgreSql() throws SQLException {
        // PostgreSQL with auto-commit off: success -> sets and releases savepoint.
        final Connection pgConn = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        final Savepoint sp = mock(Savepoint.class);
        when(pgConn.getMetaData()).thenReturn(pgMeta);
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgConn.getAutoCommit()).thenReturn(false);
        when(pgConn.setSavepoint()).thenReturn(sp);

        assertEquals("ok", JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> "ok"));
        verify(pgConn).releaseSavepoint(sp);
        verify(pgConn, never()).rollback(any(Savepoint.class));

        // PostgreSQL failure -> rolls back & releases savepoint, preserves primary SQLException.
        final SQLException probeFailure = new SQLException("probe-failed");
        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> {
            throw probeFailure;
        }));
        assertSame(probeFailure, thrown);
        verify(pgConn).rollback(sp);

        // PostgreSQL failure where rollback throws VirtualMachineError -> VM error takes precedence.
        final OutOfMemoryError rollbackVmError = new OutOfMemoryError("rb-oom");
        doThrow(rollbackVmError).when(pgConn).rollback(sp);
        final OutOfMemoryError vmThrown = assertThrows(OutOfMemoryError.class, () -> JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> {
            throw new SQLException("probe-failed-2");
        }));
        assertSame(rollbackVmError, vmThrown);
        assertEquals(1, vmThrown.getSuppressed().length);

        // MySQL -> no savepoint created.
        final Connection mysqlConn = mock(Connection.class);
        final DatabaseMetaData mysqlMeta = mock(DatabaseMetaData.class);
        when(mysqlConn.getMetaData()).thenReturn(mysqlMeta);
        when(mysqlMeta.getDatabaseProductName()).thenReturn("MySQL");

        assertEquals(123, JdbcUtil.runWithTableProbeSavepoint(mysqlConn, () -> 123));
        verify(mysqlConn, never()).setSavepoint();
    }

    @Test
    public void testTableExists_FallbackProbeSuccessInTransaction_ReleasesSavepoint() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);

        assertTrue(JdbcUtil.tableExists(mockConnection, "present_tbl"));

        verify(mockConnection).prepareStatement("SELECT 1 FROM present_tbl WHERE 1 > 2");
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).rollback(savepoint);
    }

    // A driver without savepoint support: the probe still runs (without a savepoint). A present table is reported; a missing
    // one is no longer answered with false, since the failed probe has left the open PostgreSQL transaction aborted (25P02):
    // the "table not found" failure is propagated instead (see JdbcUtilMetadataTest for the auto-commit case).
    @Test
    public void testTableExists_FallbackProbeInTransaction_SavepointsUnsupported_ProbesWithoutSavepoint() throws SQLException {
        final SQLException notFound = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenThrow(new java.sql.SQLFeatureNotSupportedException("savepoints"));
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);

        assertTrue(JdbcUtil.tableExists(mockConnection, "present_tbl"));
        assertSame(notFound, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "missing_tbl")).getCause());

        verify(mockConnection, never()).rollback(org.mockito.ArgumentMatchers.any(java.sql.Savepoint.class));
        verify(mockConnection, never()).releaseSavepoint(org.mockito.ArgumentMatchers.any(java.sql.Savepoint.class));
    }

    // Databases that roll back only the failed statement (MySQL, Oracle, SQL Server, ...) need no savepoint: the
    // "table not found" probe failure leaves the caller's transaction usable.
    @Test
    public void testTableExists_FallbackProbeInTransaction_NonPostgreSQL_NoSavepoint() throws SQLException {
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2"))
                .thenThrow(new SQLException("Table 'missing_tbl' doesn't exist", "42S02"));

        for (final String productName : new String[] { "MySQL", "Oracle", "Microsoft SQL Server" }) {
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);

            assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"), productName);
            assertTrue(JdbcUtil.tableExists(mockConnection, "present_tbl"), productName);
        }

        verify(mockConnection, never()).setSavepoint();
        verify(mockConnection, never()).rollback(org.mockito.ArgumentMatchers.any(java.sql.Savepoint.class));
        verify(mockConnection, never()).releaseSavepoint(org.mockito.ArgumentMatchers.any(java.sql.Savepoint.class));
    }

    // BUG FIX: in a transaction (auto-commit off) the tableExists fallback probe must run under a savepoint and roll
    // back to it when the probe fails. On PostgreSQL an expected "relation does not exist" error otherwise aborts the
    // caller's whole transaction ("current transaction is aborted") although tableExists just returns false.
    @Test
    public void testTableExists_FallbackProbeFailureInTransaction_RollsBackToSavepoint() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"missing_tbl\" does not exist", "42P01"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // A probe failure that is not "table not found" is still propagated, after the savepoint restored the transaction;
    // a failing rollback is attached to it as suppressed.
    @Test
    public void testTableExists_FallbackProbeOtherErrorInTransaction_RollsBackAndPropagates() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final SQLException probeFailure = new SQLException("could not read block 0 in file", "XX001");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT 1 FROM secret_tbl WHERE 1 > 2")).thenThrow(probeFailure);
        doThrow(rollbackFailure).when(mockConnection).rollback(savepoint);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "secret_tbl"));

        assertSame(probeFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { rollbackFailure }, probeFailure.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // PostgreSQL-compatible products reporting their own product name are also probed under a savepoint.
    @Test
    public void testTableExists_FallbackProbeFailureInTransaction_Redshift_RollsBackToSavepoint() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("Redshift");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"missing_tbl\" does not exist", "42P01"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    public void testIsInTransaction() throws SQLException {
        assertFalse(JdbcUtil.isInTransaction(mockDataSource));

        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        assertTrue(JdbcUtil.isInTransaction(mockDataSource));
        tran.rollbackIfNotCommitted();
    }

    @Test
    @DisplayName("isInTransaction should not propagate LinkageError when Spring is on classpath but mismatched")
    public void testIsInTransactionToleratesLinkageError() throws Exception {
        // The Spring transaction check should catch any LinkageError subtype (NoClassDefFoundError, NoSuchMethodError, etc.) —
        // not just NoClassDefFoundError — so that an absent/mismatched Spring on the classpath does not crash callers. The check
        // reads Spring's thread-bound transaction state only: it acquires no connection. The ownership lookup (getResource) runs
        // first, and the completion check only for a holder owned by a transaction.
        assertTrue(JdbcUtil.isInSpring, "Spring is on the test class path");

        try (org.mockito.MockedStatic<org.springframework.transaction.support.TransactionSynchronizationManager> synchronizationManager = org.mockito.Mockito
                .mockStatic(org.springframework.transaction.support.TransactionSynchronizationManager.class)) {
            synchronizationManager
                    .when(() -> org.springframework.transaction.support.TransactionSynchronizationManager.getResource(org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new NoSuchMethodError("incompatible Spring API"));

            assertFalse(JdbcUtil.isInTransaction(mockDataSource));
            verify(mockDataSource, never()).getConnection();
        }

        final java.sql.Connection springConnection = mock(java.sql.Connection.class);
        final org.springframework.jdbc.datasource.ConnectionHolder holder = new org.springframework.jdbc.datasource.ConnectionHolder(() -> springConnection);

        try (org.mockito.MockedStatic<org.springframework.transaction.support.TransactionSynchronizationManager> synchronizationManager = org.mockito.Mockito
                .mockStatic(org.springframework.transaction.support.TransactionSynchronizationManager.class)) {
            synchronizationManager
                    .when(() -> org.springframework.transaction.support.TransactionSynchronizationManager.getResource(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(holder);
            synchronizationManager.when(org.springframework.transaction.support.TransactionSynchronizationManager::isSynchronizationActive)
                    .thenThrow(new NoSuchMethodError("incompatible Spring API"));

            assertTrue(JdbcUtil.isInTransaction(mockDataSource), "an owned holder, whose completion can't be checked");
        }

        // Round 15 review: a LinkageError from the driver, reading the auto-commit mode of the bound connection, was taken for one of
        // Spring's own and answered "no transaction" (MANDATORY failed, NEVER ran). It propagates, as from getConnection.
        final NoClassDefFoundError driverFailure = new NoClassDefFoundError("a driver class");
        final java.sql.Connection brokenConnection = mock(java.sql.Connection.class);
        when(brokenConnection.getAutoCommit()).thenThrow(driverFailure);
        final org.springframework.jdbc.datasource.ConnectionHolder brokenHolder = new org.springframework.jdbc.datasource.ConnectionHolder(
                () -> brokenConnection);

        try (org.mockito.MockedStatic<org.springframework.transaction.support.TransactionSynchronizationManager> synchronizationManager = org.mockito.Mockito
                .mockStatic(org.springframework.transaction.support.TransactionSynchronizationManager.class)) {
            synchronizationManager
                    .when(() -> org.springframework.transaction.support.TransactionSynchronizationManager.getResource(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(brokenHolder);

            assertSame(driverFailure, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.isInTransaction(mockDataSource)));
        }

        // External review (P1, P2): the same for a LinkageError from the holder's connection handle (an ORM transaction manager
        // hands out its connection through the provider's code). Caught as Spring's own, it answered "no transaction", and a
        // transaction begun then took Spring's still-bound connection as one of its own: its commit committed the Spring
        // transaction's earlier work. It propagates now, before a connection is taken.
        final java.sql.Connection ormConnection = mock(java.sql.Connection.class);
        final java.util.concurrent.atomic.AtomicInteger handleCalls = new java.util.concurrent.atomic.AtomicInteger();
        final NoClassDefFoundError providerFailure = new NoClassDefFoundError("a provider class");
        final org.springframework.jdbc.datasource.ConnectionHolder ormHolder = new org.springframework.jdbc.datasource.ConnectionHolder(() -> {
            if (handleCalls.getAndIncrement() == 0) {
                throw providerFailure; // fails once
            }

            return ormConnection;
        });

        // This fixture represents an existing tracked ORM transaction. Keep testing the provider's LinkageError rather
        // than the separate missing-tracker precondition for participating scopes.
        SpringTransactionOwners.began(new Object(), ormHolder, () -> false, "provider failure fixture");

        try (org.mockito.MockedStatic<org.springframework.transaction.support.TransactionSynchronizationManager> synchronizationManager = org.mockito.Mockito
                .mockStatic(org.springframework.transaction.support.TransactionSynchronizationManager.class)) {
            synchronizationManager
                    .when(() -> org.springframework.transaction.support.TransactionSynchronizationManager.getResource(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(ormHolder);

            assertSame(providerFailure, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.beginTransaction(mockDataSource)));
            verify(ormConnection, never()).commit();
            verify(mockDataSource, never()).getConnection();
            assertFalse(
                    JdbcUtil.isInTransaction(mockDataSource) && TransactionContext.getTransaction(mockDataSource, SqlTransaction.CreatedBy.JDBC_UTIL) != null,
                    "no transaction was begun");
        }
    }

    @Test
    public void testBeginTransaction() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        assertNotNull(tran);
        assertTrue(tran.isActive(), "newly begun transaction should be active");
        // The data source should now be marked as in-transaction
        assertTrue(JdbcUtil.isInTransaction(mockDataSource));
        tran.rollbackIfNotCommitted();
    }

    @Test
    public void testBeginTransactionWithIsolation() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);
        assertNotNull(tran);
        assertTrue(tran.isActive(), "newly begun transaction should be active");
        assertEquals(IsolationLevel.READ_COMMITTED, tran.isolationLevel(), "isolation level should match the requested level");
        tran.rollbackIfNotCommitted();
    }

    @Test
    public void testBeginTransactionRejectsUnsupportedIsolationBeforeAcquiringConnection() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.NONE));
        verifyNoInteractions(mockDataSource);
    }

    @Test
    void failureLoggingNewTransactionReleasesTheConnectionBeforeTheScopeIsPublished() throws SQLException {
        final Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final DataSource source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(connection);
        final AssertionError failure = new AssertionError("failed to log new transaction");
        final AtomicInteger errors = new AtomicInteger();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Created new SqlTransaction", errors, () -> failure,
                () -> assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(source, IsolationLevel.SERIALIZABLE))));

        assertEquals(1, errors.get());
        assertNull(TransactionContext.getTransaction(source, SqlTransaction.CreatedBy.JDBC_UTIL));
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).setAutoCommit(true);
        verify(connection).close();
    }

    @Test
    public void testCallInTransaction() throws SQLException {
        String result = JdbcUtil.callInTransaction(mockDataSource, () -> "test");
        assertEquals("test", result);
    }

    @Test
    public void testCallInTransactionWithConnection() throws SQLException {
        String result = JdbcUtil.callInTransaction(mockDataSource, conn -> {
            assertNotNull(conn);
            return "test";
        });
        assertEquals("test", result);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void connectionCallbackFailureSurvivesRollbackFailure(final boolean returnsValue) throws SQLException {
        final IllegalStateException callbackFailure = new IllegalStateException("business failure");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        doThrow(rollbackFailure).when(mockConnection).rollback();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
            if (returnsValue) {
                JdbcUtil.callInTransaction(mockDataSource, connection -> {
                    assertSame(mockConnection, connection);
                    throw callbackFailure;
                });
            } else {
                JdbcUtil.runInTransaction(mockDataSource, connection -> {
                    assertSame(mockConnection, connection);
                    throw callbackFailure;
                });
            }
        });

        assertSame(callbackFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(rollbackFailure, thrown.getSuppressed()[0].getCause());
        verify(mockConnection).rollback();
        verify(mockConnection, never()).commit();
        verify(mockConnection).close();
    }

    @Test
    public void testCallInTransactionPreservesCallbackFailureWhenRollbackFails() throws SQLException {
        final IllegalStateException callbackFailure = new IllegalStateException("business failure");
        doThrow(new SQLException("rollback failure")).when(mockConnection).rollback();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
            throw callbackFailure;
        }));

        assertTrue(thrown == callbackFailure);
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException);
        assertEquals("rollback failure", thrown.getSuppressed()[0].getCause().getMessage());
    }

    @Test
    @DisplayName("transaction callback preserves a failure object reused by rollback")
    public void testTransactionCommandDoesNotSelfSuppressReusedRollbackFailure() throws SQLException {
        final IllegalStateException sharedFailure = new IllegalStateException("shared command/rollback failure");
        doThrow(sharedFailure).when(mockConnection).rollback();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
            throw sharedFailure;
        }));

        assertSame(sharedFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
    }

    @Test
    public void testRunInTransaction() throws SQLException {
        final boolean[] executed = { false };
        JdbcUtil.runInTransaction(mockDataSource, () -> {
            executed[0] = true;
        });
        assertTrue(executed[0]);
    }

    @Test
    public void testRunInTransactionWithConnection() throws SQLException {
        final boolean[] executed = { false };
        JdbcUtil.runInTransaction(mockDataSource, conn -> {
            assertNotNull(conn);
            executed[0] = true;
        });
        assertTrue(executed[0]);
    }

    @Test
    void callAndRunInTransactionWithIsolationLevelValidateAndApplyIsolation() throws SQLException {
        final DataSource mockDs = mock(DataSource.class);

        // Validation happens before acquiring a connection.
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, null, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.NONE, () -> 1));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.READ_COMMITTED, (Throwables.Callable<Integer, RuntimeException>) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.NONE, (Connection c) -> 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, null, () -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, IsolationLevel.NONE, () -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, IsolationLevel.NONE, (Connection c) -> {
        }));
        verify(mockDs, never()).getConnection();

        // Applies isolation on real H2 connection and commits.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:tx_isolation_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection keeper = ds.getConnection()) {
            final int seenCallable = JdbcUtil.callInTransaction(ds, IsolationLevel.SERIALIZABLE, () -> {
                final TransactionContext ctx = TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL);
                assertNotNull(ctx);
                return ctx.connection().getTransactionIsolation();
            });
            assertEquals(Connection.TRANSACTION_SERIALIZABLE, seenCallable);

            final int seenFunction = JdbcUtil.callInTransaction(ds, IsolationLevel.READ_COMMITTED, Connection::getTransactionIsolation);
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, seenFunction);

            final AtomicInteger seenRunnable = new AtomicInteger();
            JdbcUtil.runInTransaction(ds, IsolationLevel.REPEATABLE_READ, () -> {
                final TransactionContext ctx = TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL);
                assertNotNull(ctx);
                seenRunnable.set(ctx.connection().getTransactionIsolation());
            });
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, seenRunnable.get());

            final AtomicInteger seenConsumer = new AtomicInteger();
            JdbcUtil.runInTransaction(ds, IsolationLevel.SERIALIZABLE, conn -> seenConsumer.set(conn.getTransactionIsolation()));
            assertEquals(Connection.TRANSACTION_SERIALIZABLE, seenConsumer.get());
        }
    }

    @Test
    public void testCallOutsideTransaction() throws SQLException {
        String result = JdbcUtil.callOutsideTransaction(mockDataSource, () -> "test");
        assertEquals("test", result);
    }

    @Test
    public void testCallOutsideTransactionWithDataSource() throws SQLException {
        String result = JdbcUtil.callOutsideTransaction(mockDataSource, ds -> {
            assertNotNull(ds);
            return "test";
        });
        assertEquals("test", result);
    }

    // Test callOutsideTransaction when inside a transaction - runs outside the transaction
    @Test
    public void testCallOutsideTransaction_WhileInTransaction() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        try {
            // The call should execute outside the active transaction
            String result = JdbcUtil.callOutsideTransaction(mockDataSource, () -> "outsideResult");
            assertEquals("outsideResult", result);
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testCallOutsideTransactionWithDS_WhileInTransaction() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        try {
            String result = JdbcUtil.callOutsideTransaction(mockDataSource, ds -> {
                assertNotNull(ds);
                return "dsResult";
            });
            assertEquals("dsResult", result);
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testRunOutsideTransaction() throws SQLException {
        final boolean[] executed = { false };
        JdbcUtil.runOutsideTransaction(mockDataSource, () -> {
            executed[0] = true;
        });
        assertTrue(executed[0]);
    }

    @Test
    public void testRunOutsideTransactionWithDataSource() throws SQLException {
        final boolean[] executed = { false };
        JdbcUtil.runOutsideTransaction(mockDataSource, ds -> {
            assertNotNull(ds);
            executed[0] = true;
        });
        assertTrue(executed[0]);
    }

    @Test
    public void testRunOutsideTransaction_WhileInTransaction() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        try {
            boolean[] ran = { false };
            JdbcUtil.runOutsideTransaction(mockDataSource, () -> ran[0] = true);
            assertTrue(ran[0]);
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testRunOutsideTransactionWithDS_WhileInTransaction() throws SQLException {
        SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);
        try {
            boolean[] ran = { false };
            JdbcUtil.runOutsideTransaction(mockDataSource, ds -> {
                assertNotNull(ds);
                ran[0] = true;
            });
            assertTrue(ran[0]);
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testRunWithoutUsingSpringTransaction() {
        final boolean[] executed = { false };
        JdbcUtil.runIgnoringSpringTransaction(() -> {
            executed[0] = true;
        });
        assertTrue(executed[0]);
    }

    @Test
    public void testCallWithoutUsingSpringTransaction() {
        String result = JdbcUtil.callIgnoringSpringTransaction(() -> "test");
        assertEquals("test", result);
    }

    // Every statement joins the thread's transaction, a batch of a plain read included: it runs on the transaction's
    // connection. A for-update-only transaction used to run it on a connection of its own.
    @ParameterizedTest(name = "large={0}")
    @ValueSource(booleans = { false, true })
    public void testExecuteBatchUpdate_PlainReadJoinsTheTransaction(final boolean large) throws SQLException {
        final String sql = "SELECT id FROM account WHERE id = ?";
        final PreparedStatement readStatement = mock(PreparedStatement.class);
        when(mockConnection.prepareStatement(sql)).thenReturn(readStatement);
        when(readStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(readStatement.executeLargeBatch()).thenReturn(new long[] { 1, 1 });
        final List<Object[]> rows = List.of(new Object[] { 1 }, new Object[] { 2 });
        final SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);

        try {
            assertEquals(2, large ? JdbcUtil.executeLargeBatchUpdate(mockDataSource, sql, rows) : JdbcUtil.executeBatchUpdate(mockDataSource, sql, rows));

            assertTrue(tran.isActive());
            verify(readStatement, times(2)).addBatch();
            verify(mockDataSource, times(1)).getConnection();
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    // JU-C-5: markSpringTransactionRollbackOnly catches a LinkageError out of the Spring adapter (Spring's transaction classes
    // failing to load or link), logs it and rethrows it. Swallowed, the error made a rollback that marked nothing look complete:
    // the generated IDs were put back although Spring may commit the rows; propagated, SqlTransaction leaves the undo to
    // Spring's outcome. The adapter is a private nested class: mocked as a static through its reflected method.
    @Test
    public void testMarkSpringTransactionRollbackOnly_PropagatesALinkageErrorOutOfTheSpringAdapter() throws Exception {
        final Class<?> springRollbackActions = Class.forName("com.landawn.abacus.jdbc.JdbcUtil$SpringRollbackActions");
        final java.lang.reflect.Method markRollbackOnly = springRollbackActions.getDeclaredMethod("markRollbackOnly", Object.class);
        markRollbackOnly.setAccessible(true);
        final NoClassDefFoundError failure = new NoClassDefFoundError("org/springframework/transaction/support/TransactionSynchronizationManager");

        try (org.mockito.MockedStatic<?> adapter = org.mockito.Mockito.mockStatic(springRollbackActions)) {
            adapter.when(() -> markRollbackOnly.invoke(null, mockDataSource)).thenThrow(failure);

            assertSame(failure, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(mockDataSource)));
            adapter.verify(() -> markRollbackOnly.invoke(null, mockDataSource));
        }

        verifyNoInteractions(mockDataSource);
    }

    @Tag("integration")
    @Test
    void outsideTransactionDetectsAndRollsBackLeakedTransactionWhenNoneWasActive() throws Exception {
        final DataSource h2Ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:tx_outside_leak_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        try {
            JdbcUtil.execute(h2Ds, "CREATE TABLE tx_item (id INT PRIMARY KEY, name VARCHAR(64))");
            final AtomicReference<SqlTransaction> leakedRef = new AtomicReference<>();

            final IllegalStateException ex = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(h2Ds, () -> {
                final SqlTransaction leaked = JdbcUtil.beginTransaction(h2Ds);
                leakedRef.set(leaked);
                JdbcUtil.executeUpdate(h2Ds, "INSERT INTO tx_item (id, name) VALUES (99, 'leaked')");
            }));

            assertTrue(ex.getMessage().contains("JdbcUtil.runOutsideTransaction"));
            assertFalse(JdbcUtil.isInTransaction(h2Ds), "Leaked transaction must be unregistered from the thread");
            assertEquals(SqlTransaction.Status.ROLLED_BACK, leakedRef.get().status());
            assertEquals(0, JdbcUtil.prepareQuery(h2Ds, "SELECT COUNT(*) FROM tx_item WHERE id = 99").queryForInt().orElse(-1));

            final RuntimeException primary = assertThrows(RuntimeException.class, () -> JdbcUtil.callOutsideTransaction(h2Ds, () -> {
                JdbcUtil.beginTransaction(h2Ds);
                JdbcUtil.executeUpdate(h2Ds, "INSERT INTO tx_item (id, name) VALUES (100, 'leaked2')");
                throw new IllegalArgumentException("cmd boom");
            }));
            assertEquals("cmd boom", primary.getMessage());
            assertTrue(Arrays.stream(primary.getSuppressed()).anyMatch(IllegalStateException.class::isInstance));
            assertFalse(JdbcUtil.isInTransaction(h2Ds));
            assertEquals(0, JdbcUtil.prepareQuery(h2Ds, "SELECT COUNT(*) FROM tx_item WHERE id = 100").queryForInt().orElse(-1));
        } finally {
            if (h2Ds instanceof AutoCloseable closeable) {
                closeable.close();
            }
        }
    }

    // ---- Answered Failure Error Scope & Savepoint Restore VirtualMachineError Precedence ----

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

    @Test
    void tableExistsIgnoresAbstractMethodErrorOfRelease() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound());
        doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(savepoint);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
    }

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

    @Test
    void dropTableIfExistsAnswersFalseDespiteStatementCloseErrorOfConcurrentlyFailedDrop() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(tableNotFound());
        doNothing().doThrow(new LinkageError("close failed")).when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        verify(mockConnection).rollback(savepoint);
    }

    @Test
    void createTableIfNotExistsAnswersFalseDespiteStatementCloseErrorWhenCreatedConcurrently() throws SQLException {
        postgreSqlInTransaction();
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), new SQLException("relation \"users\" already exists", "42P07")).thenReturn(false);
        doNothing().doThrow(new LinkageError("close failed")).doNothing().when(mockPreparedStatement).close();

        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        verify(mockPreparedStatement, times(3)).close();
    }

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
        verify(mockConnection, times(3)).rollback(savepoint);
    }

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

    @Test
    void tableExistsPropagatesOutOfMemoryErrorOfRollback() throws SQLException {
        final Savepoint savepoint = postgreSqlInTransaction();
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final OutOfMemoryError rollbackError = new OutOfMemoryError("rollback");
        doThrow(rollbackError).when(mockConnection).rollback(savepoint);

        assertSame(rollbackError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(rollbackError, probeFailure);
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

    @Test
    void tableExistsPropagatesOutOfMemoryErrorOfAutoCommitRead() throws SQLException {
        postgreSqlInTransaction();
        final OutOfMemoryError autoCommitError = new OutOfMemoryError("getAutoCommit");
        when(mockConnection.getAutoCommit()).thenReturn(false).thenThrow(autoCommitError);
        when(mockConnection.setSavepoint()).thenThrow(new SQLException("savepoints unsupported"));
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);

        assertSame(autoCommitError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        assertSuppresses(autoCommitError, probeFailure);
    }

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
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(dropFailure);
        final StackOverflowError releaseError = new StackOverflowError("release");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(dropSavepoint);

        assertSame(releaseError, assertThrows(StackOverflowError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
        assertSuppresses(releaseError, dropFailure);
        verify(mockConnection).rollback(dropSavepoint);
    }
}
