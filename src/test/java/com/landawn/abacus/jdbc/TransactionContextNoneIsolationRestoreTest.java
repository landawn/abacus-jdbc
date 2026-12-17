package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * A connection that reports {@link Connection#TRANSACTION_NONE} as its isolation level has no level that
 * {@link Connection#setTransactionIsolation(int)} accepts back (JDBC forbids passing {@code TRANSACTION_NONE}). The
 * transaction must not try to "restore" it unless the level was actually changed since.
 */
public class TransactionContextNoneIsolationRestoreTest extends TestBase {

    private static Connection noneReportingConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_NONE);
        // As drivers following the JDBC contract do: TRANSACTION_NONE is not a usable argument.
        doThrow(new SQLException("Invalid isolation level: 0")).when(conn).setTransactionIsolation(Connection.TRANSACTION_NONE);
        return conn;
    }

    private static DataSource dataSourceOf(final Connection conn) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        return ds;
    }

    @Test
    public void testDefaultIsolationTransactionDoesNotResetToTransactionNone() throws SQLException {
        final Connection conn = noneReportingConnection();

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.DEFAULT)) {
            tran.commit();
        }

        verify(conn).commit();
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).setAutoCommit(true);
        verify(conn).close();
    }

    @Test
    public void testRolledBackDefaultIsolationTransactionDoesNotResetToTransactionNone() throws SQLException {
        final Connection conn = noneReportingConnection();

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.DEFAULT)) {
            tran.rollback();
        }

        verify(conn).rollback();
        verify(conn, never()).setTransactionIsolation(anyInt());
        verify(conn).close();
    }

    @Test
    public void testNestedScopeOnDriverIgnoringLevelsCommitsWithoutResettingToTransactionNone() throws SQLException {
        // The driver accepts levels but keeps reporting TRANSACTION_NONE (it ignores them).
        final Connection conn = noneReportingConnection();
        final DataSource ds = dataSourceOf(conn);

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            try (SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)) {
                assertEquals(2, outer.context().depth());
                // The nested exit used to call setTransactionIsolation(TRANSACTION_NONE), which threw here.
                nested.commit();
            }

            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());
            outer.commit();
            assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
        }

        verify(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).commit();
    }

    @Test
    public void testRejectedNestedLevelDoesNotMarkRollbackOnlyWhenNothingChanged() throws SQLException {
        final Connection conn = noneReportingConnection();
        doThrow(new SQLException("SERIALIZABLE not supported")).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);

        final DataSource ds = dataSourceOf(conn);

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
            assertEquals(1, outer.context().depth());

            // The driver rejected the change and still reports its level: there is nothing to restore, so the failed restore
            // to TRANSACTION_NONE must not make the transaction rollback-only.
            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());
            outer.commit();
            assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
        }

        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).commit();
    }

    @Test
    void rejectedInitialLevelDoesNotTryToRestoreNone() throws SQLException {
        final Connection conn = noneReportingConnection();
        final SQLException rejected = new SQLException("SERIALIZABLE not supported");
        doThrow(rejected).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        final DataSource ds = dataSourceOf(conn);

        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
        assertEquals(0, rejected.getSuppressed().length);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).close();
    }

    @Test
    void nestedCloseWithoutCommitRollsBackWithoutRestoringNone() throws SQLException {
        final Connection conn = noneReportingConnection();
        final DataSource ds = dataSourceOf(conn);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            try (SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)) {
                assertEquals(2, outer.context().depth());
            }
            assertEquals(1, outer.context().depth());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        }
        verify(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).rollback();
    }

    @Test
    public void testChangedLevelIsStillRestoredWhenOriginalWasTransactionNone() throws SQLException {
        // A driver that models "no isolation" as a settable state: it reports the level it was given.
        final Connection conn = mock(Connection.class);
        final AtomicInteger level = new AtomicInteger(Connection.TRANSACTION_NONE);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenAnswer(invocation -> level.get());
        doAnswer(invocation -> {
            level.set(invocation.getArgument(0));
            return null;
        }).when(conn).setTransactionIsolation(anyInt());

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.READ_COMMITTED)) {
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, level.get());
            tran.commit();
        }

        verify(conn, times(1)).setTransactionIsolation(Connection.TRANSACTION_NONE);
        assertEquals(Connection.TRANSACTION_NONE, level.get());
    }
}
