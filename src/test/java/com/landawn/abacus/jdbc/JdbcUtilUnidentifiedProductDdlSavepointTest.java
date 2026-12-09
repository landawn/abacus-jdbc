package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * {@code tableExists}/{@code getColumnNames}, {@code createTableIfNotExists} and {@code dropTableIfExists} in a transaction on
 * a database whose driver reports a {@code null} or blank product name. Such a database cannot be identified and may be
 * PostgreSQL-compatible, where a failed statement aborts the transaction:
 * <ul>
 * <li>the {@code CREATE}/{@code DROP} runs under a savepoint like on PostgreSQL (as for missing or unreadable metadata);</li>
 * <li>the existence probe runs under a savepoint if one can be set, and is rolled back to it when it fails, so the
 * {@code CREATE} after a missing-table answer finds a usable transaction (4.10.0 probed without a savepoint);</li>
 * <li>if no savepoint can be set, the probe failure is answered as in 4.10.0 ({@code false} for a missing table) instead of
 * being thrown as on an identified PostgreSQL.</li>
 * </ul>
 * An identified non-PostgreSQL database uses no savepoint at all.
 */
class JdbcUtilUnidentifiedProductDdlSavepointTest extends JdbcUtilTestSupport {

    private static final String SCHEMA = "CREATE TABLE users (id INT)";

    private final List<Savepoint> savepoints = new ArrayList<>();

    private static SQLException tableNotFound() {
        return new SQLException("Table \"USERS\" not found", "42S02");
    }

    /** In a transaction; every {@code setSavepoint()} returns a new savepoint, recorded in {@link #savepoints}. */
    private void useProductInTransaction(final String productName) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenAnswer(inv -> {
            final Savepoint savepoint = mock(Savepoint.class);
            savepoints.add(savepoint);
            return savepoint;
        });
    }

    /**
     * Models PostgreSQL's transaction semantics on {@code mockConnection}: a failed statement aborts the transaction, and until
     * it is rolled back to a savepoint every further statement, including {@code setSavepoint()}, fails with 25P02.
     */
    private final class PostgreSqlTransaction {
        boolean aborted;
        boolean tableCreated;
        boolean savepointsSupported = true;
        String sql;
        final List<String> executed = new ArrayList<>();

        PostgreSqlTransaction(final String productName) throws SQLException {
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
            when(mockConnection.getAutoCommit()).thenReturn(false);

            final Answer<Object> prepare = inv -> {
                sql = inv.getArgument(0);
                return mockPreparedStatement;
            };
            when(mockConnection.prepareStatement(anyString())).thenAnswer(prepare);
            when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(prepare);

            when(mockPreparedStatement.execute()).thenAnswer(inv -> {
                failIfAborted();
                executed.add(sql);
                final String upper = sql.toUpperCase(Locale.ROOT);

                if (upper.startsWith("CREATE TABLE")) {
                    if (tableCreated) {
                        aborted = true;
                        throw new SQLException("relation \"users\" already exists", "42P07");
                    }
                    tableCreated = true;
                } else if (upper.startsWith("SELECT") && !tableCreated) {
                    aborted = true;
                    throw new SQLException("relation \"users\" does not exist", "42P01");
                }

                return false;
            });

            when(mockConnection.setSavepoint()).thenAnswer(inv -> {
                if (!savepointsSupported) {
                    throw new SQLFeatureNotSupportedException("savepoints are not supported");
                }
                failIfAborted();
                final Savepoint savepoint = mock(Savepoint.class);
                savepoints.add(savepoint);
                return savepoint;
            });
            doAnswer(inv -> {
                assertTrue(savepoints.contains(inv.getArgument(0)));
                aborted = false;
                return null;
            }).when(mockConnection).rollback(any(Savepoint.class));
            doAnswer(inv -> {
                failIfAborted();
                return null;
            }).when(mockConnection).releaseSavepoint(any(Savepoint.class));
        }

        private void failIfAborted() throws SQLException {
            if (aborted) {
                throw new SQLException("current transaction is aborted, commands ignored until end of transaction block", "25P02");
            }
        }
    }

    // ---- the reported scenario: missing table + unidentified product on PostgreSQL semantics ----

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void missingTableProbeIsRolledBackSoTheCreateSucceedsOnPostgreSqlSemantics(final String productName) throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(productName);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));

        assertTrue(tx.tableCreated);
        assertFalse(tx.aborted, "the caller's transaction must stay usable");
        assertEquals(2, savepoints.size()); // the probe's and the CREATE's
        verify(mockConnection).rollback(savepoints.get(0)); // the failed probe
        verify(mockConnection, never()).rollback(savepoints.get(1)); // the CREATE succeeded
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        assertEquals(SCHEMA, tx.executed.get(tx.executed.size() - 1));

        // The transaction still runs statements: the table is now found by the probe, under a released savepoint.
        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));
        assertFalse(tx.aborted);
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void missingTableIsAnsweredWithAUsableTransactionOnPostgreSqlSemantics(final String productName) throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(productName);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        assertFalse(tx.aborted);
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
    }

    // Without savepoints a PostgreSQL-compatible transaction can't be protected: same answers as 4.10.0 (the probe answers
    // false, the CREATE then fails), not the "table not found" failure an identified PostgreSQL reports.
    @Test
    void withoutSavepointSupportPostgreSqlSemanticsBehaveAsIn4_10_0() throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(null);
        tx.savepointsSupported = false;

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(tx.aborted);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));
        assertEquals("25P02", thrown.getSQLState());
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    // ---- the probe ----

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedProbeIsRolledBackToItsSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound());

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        assertEquals(1, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
    }

    @Test
    void successfulProbeReleasesItsSavepointForAnUnidentifiedProduct() throws SQLException {
        useProductInTransaction(" ");
        when(mockPreparedStatement.execute()).thenReturn(false);

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection).releaseSavepoint(savepoints.get(0));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    // A savepoint was obtained but can't be rolled back to: the transaction may be aborted, so, as on PostgreSQL, the failure
    // is reported instead of answered.
    @Test
    void probeFailureIsThrownWhenTheRollbackToTheSavepointFails() throws SQLException {
        useProductInTransaction(null);
        final SQLException probeFailure = tableNotFound();
        final SQLException rollbackFailure = new SQLException("rollback failed");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        doThrow(rollbackFailure).when(mockConnection).rollback(any(Savepoint.class));

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users"));

        assertSame(probeFailure, thrown.getCause());
        assertSame(rollbackFailure, probeFailure.getSuppressed()[0]);
    }

    @Test
    void runtimeFailureOfTheProbeIsRolledBackToTheSavepoint() throws SQLException {
        useProductInTransaction("");
        final IllegalStateException probeFailure = new IllegalStateException("driver bug");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);

        assertSame(probeFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.tableExists(mockConnection, "users")));

        verify(mockConnection).rollback(savepoints.get(0));
    }

    // No savepoint could be obtained: exactly the 4.10.0 answers, never the throw of an identified PostgreSQL without one.
    @ParameterizedTest(name = "setSavepoint: {0}")
    @ValueSource(strings = { "SQLFeatureNotSupportedException", "UnsupportedOperationException", "AbstractMethodError", "null" })
    void probeIsAnsweredAsIn4_10_0WhenNoSavepointCanBeSet(final String savepointBehavior) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(null);
        when(mockConnection.getAutoCommit()).thenReturn(false);

        switch (savepointBehavior) {
            case "SQLFeatureNotSupportedException" -> when(mockConnection.setSavepoint()).thenThrow(new SQLFeatureNotSupportedException("unsupported"));
            case "UnsupportedOperationException" -> when(mockConnection.setSavepoint()).thenThrow(new UnsupportedOperationException("unsupported"));
            case "AbstractMethodError" -> when(mockConnection.setSavepoint()).thenThrow(new AbstractMethodError("JDBC 2 driver"));
            default -> when(mockConnection.setSavepoint()).thenReturn(null);
        }

        final SQLException otherFailure = new SQLException("permission denied", "42501");
        // 1: missing table -> false; 2: found -> true; 3: another SQL error -> thrown.
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false).thenThrow(otherFailure);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        assertSame(otherFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users")).getCause());

        verify(mockConnection, never()).rollback(any(Savepoint.class));
        verify(mockConnection, never()).releaseSavepoint(any(Savepoint.class));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void probeUsesNoSavepointInAutoCommitMode(final String productName) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockConnection.getAutoCommit()).thenReturn(true);
        // 1: tableExists' probe (missing); 2: createTableIfNotExists' probe (missing); 3: the CREATE.
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), tableNotFound()).thenReturn(false);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));

        verify(mockConnection, never()).setSavepoint();
    }

    @ParameterizedTest(name = "product name [{0}]")
    @ValueSource(strings = { "MySQL", "H2", "Oracle" })
    void probeUsesNoSavepointForAnIdentifiedNonPostgreSqlProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
        verify(mockConnection, never()).getAutoCommit(); // no extra round trip either
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedGetColumnNamesProbeIsRolledBackToItsSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.executeQuery()).thenThrow(probeFailure);

        assertSame(probeFailure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "users")));

        assertEquals(1, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
    }

    @Test
    void getColumnNamesProbeUsesNoSavepointForAnIdentifiedNonPostgreSqlProduct() throws SQLException {
        useProductInTransaction("MySQL");
        when(mockPreparedStatement.executeQuery()).thenThrow(tableNotFound());

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
    }

    // ---- the CREATE / DROP ----

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void createRunsUnderASavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        // 1: the existence probe fails (table missing) and is rolled back to its savepoint; 2: the CREATE succeeds.
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));

        assertEquals(2, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        verify(mockConnection, never()).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedCreateIsRolledBackToTheSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        final SQLException createFailure = new SQLException("permission denied", "42501");
        // 1: the probe (missing), 2: the CREATE fails, 3: the re-check probe (still missing).
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), createFailure, tableNotFound());

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));

        assertSame(createFailure, thrown.getCause());
        assertEquals(3, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void dropRunsUnderASavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        // 1: the existence probe succeeds; 2: the DROP succeeds. Each under its own savepoint.
        when(mockPreparedStatement.execute()).thenReturn(false);

        assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        assertEquals(2, savepoints.size());
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedDropOfAConcurrentlyDroppedTableIsRolledBackAndAnsweredForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(tableNotFound());

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        verify(mockConnection).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @ValueSource(strings = { "MySQL", "H2" })
    void createAndDropRunWithoutASavepointForAnIdentifiedNonPostgreSqlProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", SCHEMA));
        assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
    }
}
