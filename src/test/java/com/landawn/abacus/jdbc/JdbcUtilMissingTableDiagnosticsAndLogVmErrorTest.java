package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * Missing-table diagnostics of Derby and DuckDB, and the handling of a logger failure on the paths that log a failure before
 * throwing it, or that keep the first failure of a drain.
 */
class JdbcUtilMissingTableDiagnosticsAndLogVmErrorTest extends JdbcUtilTestSupport {

    private static final String DERBY_MISSING = "Table/View 'ORDERS' does not exist.";
    private static final String DUCKDB_MISSING = "Catalog Error: Table with name orders does not exist!\nDid you mean \"order_items\"?";

    private static void assertSuppresses(final Throwable thrown, final Throwable suppressed) {
        assertTrue(Arrays.asList(thrown.getSuppressed()).contains(suppressed), () -> thrown + " does not suppress " + suppressed);
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // Derby and DuckDB missing-table diagnostics
    // ---------------------------------------------------------------------------------------------------------------------

    // Derby reports a missing table under 42X05 (and a DROP of one under 42Y55); DuckDB reports it with neither a SQLState nor an
    // error code. Matched only by "contains(\"not exist\")" before, they made tableExists throw instead of answering false.
    @Test
    void derbyAndDuckDbMissingTableDiagnosticsAreRecognized() {
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DERBY_MISSING, "42X05", 20000)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Table/View 'APP.ORDERS' does not exist.", "42X05", 30000)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("'DROP TABLE' cannot be performed on 'ORDERS' because it does not exist.", "42Y55")));
        // Without the SQLState (a wrapper that drops it), the message alone still identifies Derby's missing table.
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DERBY_MISSING)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DUCKDB_MISSING)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Catalog Error: Table with name \"My Orders\" does not exist!", null, 0)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Catalog Error: View with name report does not exist!")));
    }

    @ParameterizedTest
    @ValueSource(strings = { DERBY_MISSING, DUCKDB_MISSING })
    void tableExists_derbyOrDuckDbMissingTable_returnsFalse(final String message) throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(DERBY_MISSING.equals(message) ? new SQLException(message, "42X05", 20000) : new SQLException(message));

        assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void createTableIfNotExists_derbyOrDuckDbMissingTable_createsTheTable(final boolean derby) throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(derby ? new SQLException(DERBY_MISSING, "42X05", 20000) : new SQLException(DUCKDB_MISSING))
                .thenReturn(false);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "orders", "CREATE TABLE orders(id INT)"));
        verify(mockConnection).prepareStatement("CREATE TABLE orders(id INT)");
    }

    // The table exists when checked, and is gone when the DROP runs: reported as not dropped, as for the other databases.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void dropTableIfExists_derbyOrDuckDbConcurrentDrop_returnsFalse(final boolean derby) throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, null, "orders", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true);
        when(mockPreparedStatement.execute())
                .thenThrow(derby ? new SQLException("'DROP TABLE' cannot be performed on 'ORDERS' because it does not exist.", "42Y55", 30000)
                        : new SQLException(DUCKDB_MISSING));

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "orders"));
        verify(mockConnection).prepareStatement("DROP TABLE orders");
        verify(mockPreparedStatement).close();
    }

    // A missing column, function or schema, or a denied permission, must still propagate: answered as a missing table, it would
    // let createTableIfNotExists run CREATE for a table that exists.
    @ParameterizedTest
    @ValueSource(strings = { "Binder Error: Table \"orders\" does not have a column named \"email\"",
            "Binder Error: Referenced column \"email\" not found in FROM clause!", "Catalog Error: Table Function with name read_orders does not exist!",
            "Catalog Error: Scalar Function with name lookup does not exist!", "Column schema not found", "Schema sales: column email not found",
            "Column 'EMAIL' is either not in any table in the FROM list or appears within a join specification and is outside the scope of the join"
                    + " specification or appears in a HAVING clause and is not in the GROUP BY list.",
            "User 'BOB' does not have SELECT permission on column 'ID' of table 'APP'.'ORDERS'.",
            "Permission denied: table with name orders does not exist or is not visible", "Table/View 'ORDERS' does not exist: permission denied",
            "ERROR: permission denied for schema sales" })
    void tableExists_unrelatedDerbyOrDuckDbFailure_preservesDriverFailure(final String message) throws SQLException {
        final SQLException failure = new SQLException(message,
                message.startsWith("Column 'EMAIL'") ? "42X04" : message.startsWith("User 'BOB'") ? "42502" : null);
        when(mockPreparedStatement.execute()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "orders")).getCause());
        verify(mockPreparedStatement).close();
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // Missing schema: the table does not exist (as 4.10.0 answered)
    // ---------------------------------------------------------------------------------------------------------------------

    private static final String DUCKDB_MISSING_SCHEMA = "Catalog Error: Schema with name sales does not exist!";

    private static SQLException missingSchema(final String dialect) {
        return switch (dialect) {
            case "derby" -> new SQLException("Schema 'SALES' does not exist", "42Y07", 20000);
            case "postgresql" -> new SQLException("ERROR: schema \"sales\" does not exist", "3F000");
            case "duckdb" -> new SQLException(DUCKDB_MISSING_SCHEMA);
            default -> new SQLException("Schema \"SALES\" not found");
        };
    }

    @Test
    void missingSchemaDiagnosticsAreRecognized() {
        for (final String dialect : new String[] { "derby", "postgresql", "duckdb", "message" }) {
            assertTrue(JdbcUtil.isTableNotExistsException(missingSchema(dialect)), dialect);
        }
        // Without its SQLState, PostgreSQL's message alone is enough as well.
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: schema \"sales\" does not exist")));
        // A permission failure on the schema still propagates, whatever its SQLState.
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: permission denied for schema sales", "42501")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: permission denied for schema sales")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
    void tableExists_missingSchema_returnsFalse(final String dialect) throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect));

        assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
        verify(mockPreparedStatement).close();
    }

    // The table exists when checked; its schema is gone when the DROP runs.
    @ParameterizedTest
    @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
    void dropTableIfExists_missingSchemaAtDrop_returnsFalse(final String dialect) throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, null, "orders", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect));

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "orders"));
        verify(mockConnection).prepareStatement("DROP TABLE orders");
    }

    // tableExists answers false, so the CREATE runs, and fails with the database's own error for the missing schema.
    @ParameterizedTest
    @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
    void createTableIfNotExists_missingSchema_failsWithTheCreateError(final String dialect) throws SQLException {
        final SQLException createFailure = new SQLException("CREATE failed: schema SALES does not exist", "42000");
        when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect), createFailure, missingSchema(dialect));

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(mockConnection, "orders", "CREATE TABLE orders(id INT)"));
        assertSame(createFailure, thrown.getCause());
        verify(mockConnection).prepareStatement("CREATE TABLE orders(id INT)");
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // JdbcFailures.logBeforeThrowing
    // ---------------------------------------------------------------------------------------------------------------------

    @Test
    void logBeforeThrowing_virtualMachineErrorOfTheLoggerWinsOverTheReportedFailure() {
        final SQLException failure = new SQLException("reported");
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        assertSame(logError, assertThrows(OutOfMemoryError.class, () -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure)));
        assertArrayEquals(new Throwable[] { failure }, logError.getSuppressed());
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void logBeforeThrowing_ordinaryLoggerErrorIsSuppressedOnTheReportedFailure() {
        final SQLException failure = new SQLException("reported");
        final AssertionError logError = new AssertionError("appender");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure));
        assertArrayEquals(new Throwable[] { logError }, failure.getSuppressed());
    }

    @Test
    void logBeforeThrowing_reportedVirtualMachineErrorStaysPrimary() {
        final OutOfMemoryError failure = new OutOfMemoryError("reported");
        final StackOverflowError logError = new StackOverflowError("appender");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure));
        assertArrayEquals(new Throwable[] { logError }, failure.getSuppressed());
    }

    @Test
    void logBeforeThrowing_ignoredLoggerExceptionLeavesTheFailureUntouched() {
        final SQLException failure = new SQLException("reported");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw new IllegalStateException("appender");
        }, failure));
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void getDBProductInfo_virtualMachineErrorOfTheWarningPropagates() throws SQLException {
        final SQLException failure = new SQLException("metadata unavailable");
        when(mockConnection.getMetaData()).thenThrow(failure);
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to read database product metadata", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.getDBProductInfo(mockConnection))));
        assertSuppresses(logError, failure);
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void createConnection_virtualMachineErrorOfTheWarningPropagates() {
        final String url = "jdbc:h2:mem:log_vm_" + UUID.randomUUID() + ";NO_SUCH_SETTING_FOR_THIS_TEST=1";
        final StackOverflowError logError = new StackOverflowError("appender");

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to create JDBC connection", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(StackOverflowError.class, () -> JdbcUtil.createConnection(org.h2.Driver.class, url, "sa", ""))));
        assertEquals(1, logError.getSuppressed().length);
        assertTrue(logError.getSuppressed()[0] instanceof SQLException, () -> String.valueOf(logError.getSuppressed()[0]));
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // createTableIfNotExists / dropTableIfExists failure warnings
    // ---------------------------------------------------------------------------------------------------------------------

    private enum DdlSite {
        /** The CREATE fails on PostgreSQL and rolling back to its savepoint fails: the transaction is unusable. */
        CREATE_IN_UNUSABLE_TRANSACTION,
        /** The CREATE fails and the table still does not exist. */
        CREATE,
        /** The quoted DROP reports a missing table, and the unquoted retry fails. */
        DROP_RETRY,
        /** The DROP fails with an error other than a missing table. */
        DROP
    }

    private SQLException arrange(final DdlSite site) throws SQLException {
        final SQLException ddl = new SQLException("DDL failed", "42000");
        switch (site) {
            case CREATE_IN_UNUSABLE_TRANSACTION -> {
                final Savepoint probeSavepoint = mock(Savepoint.class);
                final Savepoint createSavepoint = mock(Savepoint.class);
                when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
                when(mockConnection.getAutoCommit()).thenReturn(false);
                when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, createSavepoint);
                when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), ddl);
                doThrow(new SQLException("rollback failed")).when(mockConnection).rollback(createSavepoint);
            }
            case CREATE -> when(mockPreparedStatement.execute()).thenThrow(new SQLException("missing", "42S02"), ddl, new SQLException("missing", "42S02"));
            case DROP_RETRY -> {
                final PreparedStatement retry = mock(PreparedStatement.class);
                when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
                when(mockDatabaseMetaData.getTables(null, "app", "users", null)).thenReturn(mockResultSet);
                when(mockResultSet.next()).thenReturn(true);
                when(mockPreparedStatement.execute()).thenThrow(new SQLException("quoted table missing", "42S02"));
                when(mockConnection.prepareStatement("DROP TABLE app.users")).thenReturn(retry);
                when(retry.execute()).thenThrow(ddl);
            }
            case DROP -> when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(ddl);
        }
        return ddl;
    }

    private void runDdl(final DdlSite site, final Supplier<Error> logError, final Runnable assertion) {
        final String message = site == DdlSite.CREATE_IN_UNUSABLE_TRANSACTION || site == DdlSite.CREATE ? "Failed to create table" : "Failed to drop table";
        final AtomicInteger warnings = new AtomicInteger();
        if (site == DdlSite.DROP_RETRY) {
            try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
                policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
                FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, message, warnings, logError, assertion);
            }
        } else {
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, message, warnings, logError, assertion);
        }
        assertEquals(1, warnings.get());
    }

    private static Throwable callDdl(final DdlSite site, final java.sql.Connection conn) {
        return switch (site) {
            case CREATE_IN_UNUSABLE_TRANSACTION, CREATE -> assertThrows(Throwable.class,
                    () -> JdbcUtil.createTableIfNotExists(conn, "users", "CREATE TABLE users(id INT)"));
            case DROP_RETRY -> assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(conn, "app.users"));
            case DROP -> assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(conn, "users"));
        };
    }

    // An ordinary appender Error of the failure warning is attached to the DDL failure, which stays primary.
    @ParameterizedTest
    @ValueSource(strings = { "CREATE_IN_UNUSABLE_TRANSACTION", "CREATE", "DROP_RETRY", "DROP" })
    void ddlFailureWarning_appenderErrorIsSuppressedOnTheDdlFailure(final String siteName) throws SQLException {
        final DdlSite site = DdlSite.valueOf(siteName);
        final SQLException ddl = arrange(site);
        final AssertionError logError = new AssertionError("appender");

        runDdl(site, () -> logError, () -> {
            final Throwable thrown = callDdl(site, mockConnection);
            assertTrue(thrown instanceof UncheckedSQLException, () -> String.valueOf(thrown));
            assertSame(ddl, thrown.getCause());
        });
        assertSuppresses(ddl, logError);
        verify(mockConnection, never()).close();
    }

    // An OutOfMemoryError/StackOverflowError of the failure warning propagates, with the DDL failure suppressed.
    @ParameterizedTest
    @ValueSource(strings = { "CREATE_IN_UNUSABLE_TRANSACTION", "CREATE", "DROP_RETRY", "DROP" })
    void ddlFailureWarning_virtualMachineErrorOfTheAppenderPropagates(final String siteName) throws SQLException {
        final DdlSite site = DdlSite.valueOf(siteName);
        final SQLException ddl = arrange(site);
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        runDdl(site, () -> logError, () -> assertSame(logError, callDdl(site, mockConnection)));
        assertSuppresses(logError, ddl);
        assertFalse(Arrays.asList(ddl.getSuppressed()).contains(logError));
        verify(mockConnection, never()).close();
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // discardRemainingResults after a retried lookup failure
    // ---------------------------------------------------------------------------------------------------------------------

    // The first cursor lookup fails and its retry succeeds; reading that cursor then runs out of memory.
    @Test
    void discardRemainingResults_virtualMachineErrorAfterARetriedLookupWins() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet rs = mock(ResultSet.class);
        final SQLException lookup = new SQLException("cursor lookup");
        final OutOfMemoryError rowRead = new OutOfMemoryError("row read");
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(lookup).thenReturn(rs);
        when(rs.next()).thenThrow(rowRead);

        assertSame(rowRead, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.discardRemainingResults(stmt, true, null)));
        assertArrayEquals(new Throwable[] { lookup }, rowRead.getSuppressed());
        assertEquals(0, lookup.getSuppressed().length);
        verify(rs).close();
    }

    // The update-count lookup fails and its retry succeeds; the next advance overflows the stack.
    @Test
    void discardRemainingResults_virtualMachineErrorOfTheAdvanceAfterARetriedCountWins() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final SQLException lookup = new SQLException("count lookup");
        final StackOverflowError advance = new StackOverflowError("advance");
        when(stmt.getMoreResults()).thenReturn(false).thenThrow(advance);
        when(stmt.getUpdateCount()).thenThrow(lookup).thenReturn(3);

        assertSame(advance, assertThrows(StackOverflowError.class, () -> JdbcUtil.discardRemainingResults(stmt, false, null)));
        assertArrayEquals(new Throwable[] { lookup }, advance.getSuppressed());
    }

    // Any other later failure stays a suppressed detail of the first lookup failure.
    @Test
    void discardRemainingResults_ordinaryErrorAfterARetriedLookupStaysSuppressed() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet rs = mock(ResultSet.class);
        final SQLException lookup = new SQLException("cursor lookup");
        final AssertionError rowRead = new AssertionError("row read");
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(lookup).thenReturn(rs);
        when(rs.next()).thenThrow(rowRead);

        assertSame(lookup, assertThrows(SQLException.class, () -> JdbcUtil.discardRemainingResults(stmt, true, null)));
        assertArrayEquals(new Throwable[] { rowRead }, lookup.getSuppressed());
        verify(rs).close();
    }
}
