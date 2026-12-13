package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedInterruptedException;

/**
 * Interrupt-flag restoration where {@link JdbcUtil} suppresses an undeclared {@link InterruptedException} (connection
 * release, transaction rollback, the cleanup of a batch update, LOB {@code free()}), and the rollback to the probe savepoint
 * after an {@code Error} or undeclared checked exception of the PostgreSQL search-path query.
 */
class JdbcUtilInterruptAndProbeCleanupTest extends JdbcUtilTestSupport {

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted(); // a test that checks the interrupt flag must not leave it set for the next one
    }

    @org.junit.jupiter.api.Test
    void repeatedCloseInterruptionRemainsPrimaryWithoutSettingInterruptFlag() throws SQLException {
        final var interruption = new com.landawn.abacus.exception.UncheckedInterruptedException(new InterruptedException());
        doThrow(interruption).when(mockResultSet).close();
        doThrow(interruption).when(mockStatement).close();
        assertSame(interruption, assertThrows(interruption.getClass(), () -> JdbcUtil.close(mockResultSet, mockStatement)));
        assertEquals(0, interruption.getSuppressed().length);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void interruptedStatementCloseAfterFailedResultSetClosePreservesBothFailuresAndInterrupt() throws Exception {
        final IllegalStateException failure = new IllegalStateException("result set close failed");
        final InterruptedException interrupted = new InterruptedException("statement close interrupted");
        doThrow(failure).when(mockResultSet).close();
        doAnswer(invocation -> {
            throw interrupted;
        }).when(mockStatement).close();

        assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, mockStatement)));
        assertArrayEquals(new Throwable[] { interrupted }, failure.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void interruptedCloseAfterFailedConnectionLookupPreservesInterrupt() throws Exception {
        final IllegalStateException failure = new IllegalStateException("connection lookup failed");
        final InterruptedException interrupted = new InterruptedException("result set close interrupted");
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenThrow(failure);
        doAnswer(invocation -> {
            throw interrupted;
        }).when(mockResultSet).close();

        assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, true, true)));
        assertArrayEquals(new Throwable[] { interrupted }, failure.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        verify(mockStatement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "prepared", "named", "callable" })
    void failedConnectionHandlerSetupClosesStatementBeforeReleasingConnection(final String kind) throws Exception {
        final IllegalStateException failure = new IllegalStateException("holder lookup failed");
        final Statement stmt = "callable".equals(kind) ? mockCallableStatement : mockPreparedStatement;

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.createCloseHandler(mockConnection, mockDataSource)).thenThrow(failure);

            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                switch (kind) {
                    case "prepared" -> JdbcUtil.prepareQuery(mockDataSource, "SELECT 1");
                    case "named" -> JdbcUtil.prepareNamedQuery(mockDataSource, "SELECT :id");
                    case "callable" -> JdbcUtil.prepareCallableQuery(mockDataSource, "{call test()}");
                    default -> throw new AssertionError(kind);
                }
            }));
        }

        final var order = Mockito.inOrder(stmt, mockConnection);
        order.verify(stmt).close();
        order.verify(mockConnection).close();
    }

    // ---- releaseConnectionAfter

    @Test
    void transactionSetupFailureStaysPrimaryWhenReleasingConnectionFails() throws Exception {
        final SQLException setup = new SQLException("failed to read auto-commit");
        final AssertionError release = new AssertionError("failed to close");
        when(mockConnection.getAutoCommit()).thenThrow(setup);
        doThrow(release).when(mockConnection).close();

        final var thrown = JdbcUtil.callIgnoringSpringTransaction(
                () -> assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(mockDataSource)));

        assertSame(setup, thrown.getCause());
        assertArrayEquals(new Throwable[] { release }, thrown.getSuppressed());
        assertFalse(JdbcUtil.isInTransaction(mockDataSource));
    }

    // A failed DataSource operation whose connection close throws an undeclared InterruptedException: the operation's failure
    // stays primary and the interrupt request is not lost (closeQuietly logs the close failure and re-sets the flag). Outside
    // Spring transaction support only: through it, Spring's DataSourceUtils releases the connection and logs a close failure itself.
    @Test
    void failedDataSourceQueryKeepsItsFailureAndTheInterruptWhenTheConnectionCloseIsInterrupted() throws Exception {
        final SQLException primary = new SQLException("prepare failed");
        when(mockConnection.prepareStatement(anyString())).thenThrow(primary);
        when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(primary);
        doAnswer(invocation -> {
            throw new InterruptedException("close interrupted");
        }).when(mockConnection).close();

        try {
            final Exception thrown = JdbcUtil
                    .callIgnoringSpringTransaction(() -> assertThrows(Exception.class, () -> JdbcUtil.executeQuery(mockDataSource, "SELECT 1")));

            assertSame(primary, thrown instanceof SQLException ? thrown : thrown.getCause());
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt reported by the connection close must not be lost");
            verify(mockConnection).close();
        } finally {
            Thread.interrupted();
        }
    }

    // The release failure itself (not only a close failure logged by closeQuietly) is attached to the operation's failure; an
    // undeclared InterruptedException re-sets the interrupt flag.
    @Test
    void releaseConnectionAfterSuppressesAnInterruptedReleaseAndResetsTheInterruptFlag() {
        final SQLException primary = new SQLException("operation failed");
        final InterruptedException releaseFailure = new InterruptedException("release interrupted");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.releaseConnection(mockConnection, mockDataSource)).thenAnswer(invocation -> {
                throw releaseFailure;
            });

            JdbcUtil.releaseConnectionAfter(mockConnection, mockDataSource, primary);
        }

        try {
            assertArrayEquals(new Throwable[] { releaseFailure }, primary.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException must re-set the interrupt flag");
        } finally {
            Thread.interrupted();
        }
    }

    // ---- rollbackAfterTransactionCommand (runInTransaction / callInTransaction)

    @Test
    void runInTransactionKeepsTheCommandFailurePrimaryOverAnUndeclaredCheckedRollbackFailure() throws Exception {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        final IllegalStateException commandFailure = new IllegalStateException("command failed");
        final TimeoutException rollbackFailure = new TimeoutException("rollback timed out");
        doAnswer(invocation -> {
            throw rollbackFailure;
        }).when(mockConnection).rollback();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.runInTransaction(mockDataSource, () -> {
            throw commandFailure;
        }));

        assertSame(commandFailure, thrown);
        assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
        verify(mockConnection).close();
    }

    @Test
    void callInTransactionKeepsTheCommandFailureAndTheInterruptWhenTheRollbackIsInterrupted() throws Exception {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        final IllegalStateException commandFailure = new IllegalStateException("command failed");
        final InterruptedException rollbackFailure = new InterruptedException("rollback interrupted");
        doAnswer(invocation -> {
            throw rollbackFailure;
        }).when(mockConnection).rollback();

        try {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
                throw commandFailure;
            }));

            assertSame(commandFailure, thrown);
            assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException of the rollback must re-set the interrupt flag");
        } finally {
            Thread.interrupted();
        }
    }

    // Without a command failure, an undeclared checked rollback failure propagates as itself (not wrapped).
    @Test
    void rollbackAfterTransactionCommandRethrowsAnUndeclaredCheckedRollbackFailureUnwrappedWithoutACommandFailure() throws Exception {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        final TimeoutException rollbackFailure = new TimeoutException("rollback timed out");
        doAnswer(invocation -> {
            throw rollbackFailure;
        }).when(mockConnection).rollback();
        final SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);

        final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.rollbackAfterTransactionCommand(tran, null));

        assertSame(rollbackFailure, thrown);
        assertFalse(JdbcUtil.isInTransaction(mockDataSource));
    }

    // BUG FIX: a VirtualMachineError of the rollback after a failed command was attached to the command's ordinary failure, so a
    // caller catching that failure went on after a StackOverflowError/OutOfMemoryError. It propagates now, with the command's
    // failure suppressed (re-setting the interrupt flag for a command's InterruptedException that is now only suppressed); a
    // command failure that is itself a VirtualMachineError stays primary.
    @ParameterizedTest(name = "commandFailure={0}")
    @ValueSource(strings = { "runtime", "interrupted", "vmError" })
    void virtualMachineErrorOfTheRollbackPropagatesWithTheCommandFailureSuppressed(final String commandFailureKind) throws Exception {
        when(mockConnection.getAutoCommit()).thenReturn(true);
        final StackOverflowError rollbackError = new StackOverflowError("rollback overflow");
        final Exception commandException = "interrupted".equals(commandFailureKind) ? new InterruptedException("command interrupted")
                : new IllegalStateException("command failed");
        final OutOfMemoryError commandError = new OutOfMemoryError("command out of memory");
        doThrow(rollbackError).when(mockConnection).rollback();

        try {
            final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
                if ("vmError".equals(commandFailureKind)) {
                    throw commandError;
                }

                throw commandException;
            }));

            final boolean interrupted = Thread.interrupted();

            if ("vmError".equals(commandFailureKind)) {
                assertSame(commandError, thrown);
                assertArrayEquals(new Throwable[] { rollbackError }, commandError.getSuppressed());
            } else {
                assertSame(rollbackError, thrown);
                assertArrayEquals(new Throwable[] { commandException }, rollbackError.getSuppressed());
                assertEquals(0, commandException.getSuppressed().length);
            }

            assertEquals("interrupted".equals(commandFailureKind), interrupted, "only a suppressed InterruptedException re-sets the interrupt flag");
            verify(mockConnection).close();
            assertFalse(JdbcUtil.isInTransaction(mockDataSource));
        } finally {
            Thread.interrupted();
        }
    }

    // ---- runBatchUpdate / runLargeBatchUpdate (executeBatchUpdate / executeLargeBatchUpdate on a Connection)

    /** Where the cleanup of a batch of several parameter sets (run in a transaction of its own) is interrupted. */
    enum BatchCleanupInterrupt {
        /** The batch fails, and its rollback throws an undeclared InterruptedException. */
        BATCH_FAILS_ROLLBACK_INTERRUPTED,
        /** The commit fails, and the rollback after it throws an undeclared InterruptedException. */
        COMMIT_FAILS_ROLLBACK_INTERRUPTED,
        /** The batch fails, and restoring auto-commit after the rollback throws an undeclared InterruptedException. */
        BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED
    }

    static java.util.stream.Stream<Arguments> batchCleanupInterrupts() {
        return Arrays.stream(BatchCleanupInterrupt.values())
                .flatMap(scenario -> java.util.stream.Stream.of(Arguments.of(scenario, false), Arguments.of(scenario, true)));
    }

    /** Lets {@code mockConnection} report the auto-commit mode last set, throwing {@code restoreFailure} (if any) from {@code setAutoCommit(true)}. */
    private void trackAutoCommit(final Throwable restoreFailure) throws SQLException {
        final boolean[] autoCommit = { true };
        when(mockConnection.getAutoCommit()).thenAnswer(invocation -> autoCommit[0]);
        doAnswer(invocation -> {
            final boolean value = invocation.getArgument(0);

            if (value && restoreFailure != null) {
                throw restoreFailure;
            }

            autoCommit[0] = value;
            return null;
        }).when(mockConnection).setAutoCommit(anyBoolean());
    }

    private void executeBatchUpdate(final boolean large) throws SQLException {
        final List<Object[]> parameters = Arrays.asList(new Object[] { 1 }, new Object[] { 2 });

        if (large) {
            JdbcUtil.executeLargeBatchUpdate(mockConnection, "UPDATE t SET a = ?", parameters, 10);
        } else {
            JdbcUtil.executeBatchUpdate(mockConnection, "UPDATE t SET a = ?", parameters, 10);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void batchCleanupRethrowingTheBatchInterruptionLeavesItForTheCaller(final boolean rollbackFails) throws SQLException {
        final UncheckedInterruptedException failure = new UncheckedInterruptedException(new InterruptedException());
        trackAutoCommit(rollbackFails ? null : failure);
        doThrow(failure).when(mockPreparedStatement).executeBatch();
        if (rollbackFails) {
            doThrow(failure).when(mockConnection).rollback();
        }

        assertSame(failure, assertThrows(UncheckedInterruptedException.class, () -> executeBatchUpdate(false)));
        assertFalse(Thread.currentThread().isInterrupted());
        assertEquals(0, failure.getSuppressed().length);
        verify(mockConnection).rollback();
        verify(mockConnection, Mockito.times(rollbackFails ? 0 : 1)).setAutoCommit(true);
        verify(mockPreparedStatement).close();
    }

    // BUG FIX: the cleanup of a failed batch attached an undeclared InterruptedException of the ROLLBACK (after the batch's or
    // the commit's failure), or of restoring auto-commit, to that failure, or logged it, with the interrupt flag left cleared:
    // the thread's interrupt request was lost.
    @ParameterizedTest(name = "{0}, large={1}")
    @MethodSource("batchCleanupInterrupts")
    void interruptedBatchCleanupAfterAFailureIsSuppressedAndResetsTheInterruptFlag(final BatchCleanupInterrupt scenario, final boolean large) throws Exception {
        final SQLException primary = new SQLException("primary failure");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        trackAutoCommit(scenario == BatchCleanupInterrupt.BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED ? interrupt : null);

        if (scenario == BatchCleanupInterrupt.COMMIT_FAILS_ROLLBACK_INTERRUPTED) {
            when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 1L, 1L });
            doThrow(primary).when(mockConnection).commit();
        } else {
            when(mockPreparedStatement.executeBatch()).thenThrow(primary);
            when(mockPreparedStatement.executeLargeBatch()).thenThrow(primary);
        }

        if (scenario != BatchCleanupInterrupt.BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED) {
            doAnswer(invocation -> {
                throw interrupt;
            }).when(mockConnection).rollback();
        }

        try {
            final SQLException thrown = assertThrows(SQLException.class, () -> executeBatchUpdate(large));
            final boolean interrupted = Thread.interrupted();

            assertSame(primary, thrown);
            assertArrayEquals(new Throwable[] { interrupt }, thrown.getSuppressed());
            assertTrue(interrupted, "a suppressed InterruptedException of the batch cleanup must re-set the interrupt flag");
            verify(mockConnection).rollback();
            verify(mockConnection).setAutoCommit(false);
            verify(mockPreparedStatement).close();
        } finally {
            Thread.interrupted();
        }
    }

    // The flag is left alone for an InterruptedException that propagates as the primary failure: restoring auto-commit after a
    // successful batch and commit.
    @ParameterizedTest(name = "large={0}")
    @ValueSource(booleans = { false, true })
    void interruptedAutoCommitRestoreAfterASuccessfulBatchPropagatesAndLeavesTheInterruptFlagAlone(final boolean large) throws Exception {
        final InterruptedException interrupt = new InterruptedException("interrupted");
        trackAutoCommit(interrupt);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 1L, 1L });

        try {
            assertSame(interrupt, assertThrows(InterruptedException.class, () -> executeBatchUpdate(large)));
            assertFalse(Thread.interrupted(), "an InterruptedException that propagates is the caller's to handle");
            verify(mockConnection).commit();
            verify(mockPreparedStatement).close();
        } finally {
            Thread.interrupted();
        }
    }

    // ---- Blob / Clob free()

    @Test
    void blobToStringKeepsAnUndeclaredCheckedReadFailurePrimaryAndStillFrees() throws Exception {
        final TimeoutException readFailure = new TimeoutException("read timed out");
        final SQLException freeFailure = new SQLException("free failed");
        when(mockBlob.length()).thenReturn(3L);
        doAnswer(invocation -> {
            throw readFailure;
        }).when(mockBlob).getBytes(anyLong(), anyInt());
        doThrow(freeFailure).when(mockBlob).free();

        final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.blobToString(mockBlob));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
        verify(mockBlob).free();
    }

    @Test
    void clobToStringKeepsAnUndeclaredCheckedReadFailurePrimaryAndStillFrees() throws Exception {
        final TimeoutException readFailure = new TimeoutException("read timed out");
        final SQLException freeFailure = new SQLException("free failed");
        when(mockClob.length()).thenReturn(3L);
        doAnswer(invocation -> {
            throw readFailure;
        }).when(mockClob).getSubString(anyLong(), anyInt());
        doThrow(freeFailure).when(mockClob).free();

        final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.clobToString(mockClob));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
        verify(mockClob).free();
    }

    @ParameterizedTest(name = "blob={0}")
    @ValueSource(booleans = { true, false })
    void writeLobToFileKeepsAnUndeclaredCheckedStreamFailurePrimaryAndStillFrees(final boolean binary, @TempDir final Path directory) throws Exception {
        final TimeoutException streamFailure = new TimeoutException("stream unavailable");
        final SQLException freeFailure = new SQLException("free failed");
        final File output = directory.resolve("lob.out").toFile();

        if (binary) {
            doAnswer(invocation -> {
                throw streamFailure;
            }).when(mockBlob).getBinaryStream();
            doThrow(freeFailure).when(mockBlob).free();
        } else {
            doAnswer(invocation -> {
                throw streamFailure;
            }).when(mockClob).getCharacterStream();
            doThrow(freeFailure).when(mockClob).free();
        }

        final Exception thrown = assertThrows(Exception.class, () -> {
            if (binary) {
                JdbcUtil.writeBlobToFile(mockBlob, output);
            } else {
                JdbcUtil.writeClobToFile(mockClob, output);
            }
        });

        assertSame(streamFailure, thrown);
        assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());

        if (binary) {
            verify(mockBlob).free();
        } else {
            verify(mockClob).free();
        }
    }

    // free() runs while the read failure propagates: an undeclared InterruptedException of it was attached as suppressed with the
    // interrupt flag left cleared.
    @ParameterizedTest(name = "blob={0}")
    @ValueSource(booleans = { true, false })
    void interruptedLobFreeAfterAReadFailureIsSuppressedAndResetsTheInterruptFlag(final boolean binary) throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final InterruptedException freeFailure = new InterruptedException("free interrupted");

        if (binary) {
            when(mockBlob.length()).thenThrow(readFailure);
            doAnswer(invocation -> {
                throw freeFailure;
            }).when(mockBlob).free();
        } else {
            when(mockClob.length()).thenThrow(readFailure);
            doAnswer(invocation -> {
                throw freeFailure;
            }).when(mockClob).free();
        }

        try {
            final SQLException thrown = assertThrows(SQLException.class, () -> {
                if (binary) {
                    JdbcUtil.blobToString(mockBlob);
                } else {
                    JdbcUtil.clobToString(mockClob);
                }
            });

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException of free() must re-set the interrupt flag");
        } finally {
            Thread.interrupted();
        }
    }

    // ---- getSearchPathSchemas

    @ParameterizedTest
    @ValueSource(strings = { "product", "savepoint", "query", "free", "release", "ddl" })
    void bestEffortMetadataOperationsKeepWrappedInterrupts(final String operation) throws SQLException {
        final UncheckedInterruptedException interruption = new UncheckedInterruptedException(new InterruptedException(operation));
        final Savepoint savepoint = postgreSqlInTransaction(mockStatement);
        when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(mockResultSet);

        switch (operation) {
            case "product" -> {
                when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(interruption);
                assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
                verify(mockConnection).releaseSavepoint(savepoint);
            }
            case "ddl" -> {
                when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL").thenThrow(interruption);
                when(mockPreparedStatement.execute()).thenThrow(new SQLException("missing table", "42P01")).thenReturn(false);
                assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
                // The missing-table probe and CREATE each own a savepoint.
                verify(mockConnection, Mockito.times(2)).releaseSavepoint(savepoint);
            }
            case "savepoint" -> {
                when(mockConnection.setSavepoint()).thenThrow(interruption);
                assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
            }
            case "query" -> {
                when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(interruption);
                assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
                verify(mockConnection).rollback(savepoint);
            }
            case "free" -> {
                final java.sql.Array array = mock(java.sql.Array.class);
                when(mockResultSet.next()).thenReturn(true, false);
                when(mockResultSet.getArray(1)).thenReturn(array);
                doThrow(interruption).when(array).free();
                assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
                verify(array).free();
            }
            case "release" -> {
                doThrow(interruption).when(mockConnection).releaseSavepoint(savepoint);
                assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
            }
            default -> throw new AssertionError(operation);
        }
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void unknownDriverCapabilityRetainsInterruptAndUsesKeepCurrentResult() throws SQLException {
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getUpdateCount()).thenReturn(-1);

        final var results = JdbcUtil.iterateAllResultSets(mockStatement, true);
        try (ResultSet current = results.next()) {
            assertFalse(results.hasNext());
            verify(mockStatement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            results.closeResource();
        }
    }

    @Test
    void inspectingSpringProxiesKeepsAnInterruptedLookupVisible() {
        final var proxy = mock(org.springframework.jdbc.datasource.ConnectionProxy.class);
        final var source = new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(mockDataSource);
        when(proxy.getTargetConnection()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
        JdbcUtil.detachAbortedSpringConnection(proxy, source);
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void dateConversionFallbackHandlesDisconnectedCursorsAndPreservesAnInterrupt() throws SQLException {
        when(mockStatement.getConnection()).thenThrow(new SQLException("unavailable"));
        assertTrue(JdbcUtil.checkDateType(mockStatement));
        when(mockResultSet.getStatement()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
        assertTrue(JdbcUtil.checkDateType(mockResultSet));
        assertTrue(Thread.currentThread().isInterrupted());
    }

    // An Error or undeclared checked exception of the PostgreSQL search-path query skipped the rollback to the probe savepoint,
    // leaving the caller's transaction aborted. It propagates as itself after the rollback now.
    @Test
    void searchPathQueryErrorRollsBackToTheProbeSavepoint() throws Exception {
        final LinkageError queryFailure = new LinkageError("driver class unavailable");
        final Statement searchPathStatement = mock(Statement.class);
        final Savepoint savepoint = postgreSqlInTransaction(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(queryFailure);

        assertSame(queryFailure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(searchPathStatement).close();
    }

    @Test
    void searchPathArrayUndeclaredCheckedFailureRollsBackToTheProbeSavepoint() throws Exception {
        final TimeoutException readFailure = new TimeoutException("array read timed out");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        final Statement searchPathStatement = mock(Statement.class);
        final ResultSet searchPathRows = mock(ResultSet.class);
        final Savepoint savepoint = postgreSqlInTransaction(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
        when(searchPathRows.next()).thenReturn(true, false);
        doAnswer(invocation -> {
            throw readFailure;
        }).when(searchPathRows).getArray(1);
        doThrow(rollbackFailure).when(mockConnection).rollback(savepoint);

        final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"Some Table\""));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(searchPathRows).close();
    }

    private Savepoint postgreSqlInTransaction(final Statement searchPathStatement) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        final Savepoint savepoint = mock(Savepoint.class);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        return savepoint;
    }
}
