package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.InvocationHandlerAdapter;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * A savepoint-release failure attached to a statement failure that {@code tableExists}/{@code createTableIfNotExists}/
 * {@code dropTableIfExists} answer (return {@code false}) instead of throwing, and the class-loader-neutral record of result-set
 * classes rejecting {@code absolute()} in {@link JdbcUtil#skip(ResultSet, long)}.
 */
class JdbcUtilProbeReleaseAndSkipRecordTest extends JdbcUtilTestSupport {

    private Savepoint savepoint;

    @BeforeEach
    void usePostgreSqlInTransaction() throws SQLException {
        savepoint = mock(Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
    }

    // ---- savepoint release failures on paths that answer the statement failure

    // The probe's "table not found" is answered with false; a release Error attached to it was lost with it (before 4.10.1 it
    // propagated). A release SQLException is only logged, as before.
    @Test
    void tableExistsRethrowsReleaseErrorOfAnsweredProbeFailure() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        verify(mockConnection).rollback(savepoint);
    }

    @Test
    void tableExistsAnswersFalseWhenReleaseOfAnsweredProbeFailsWithSqlException() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(savepoint);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // CREATE fails, the re-check finds the table created concurrently: false. The CREATE savepoint's release Error must propagate.
    @Test
    void createTableIfNotExistsRethrowsReleaseErrorWhenCreatedConcurrently() throws SQLException {
        final String schema = "CREATE TABLE users (id INT)";
        when(mockPreparedStatement.execute())
                .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                .thenReturn(false);
        final LinkageError releaseError = new LinkageError("release failed");
        // 1: the first probe's savepoint, 2: the CREATE's, 3: the re-check probe's
        doNothing().doThrow(releaseError).doNothing().when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", schema)));
        verify(mockConnection, times(3)).releaseSavepoint(savepoint);
    }

    @Test
    void createTableIfNotExistsAnswersFalseWhenCreatedConcurrentlyAndReleaseFailsWithSqlException() throws SQLException {
        final String schema = "CREATE TABLE users (id INT)";
        when(mockPreparedStatement.execute())
                .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                .thenReturn(false);
        doNothing().doThrow(new SQLException("release failed")).doNothing().when(mockConnection).releaseSavepoint(savepoint);

        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", schema));
    }

    // The table exists, the DROP fails with "table not found" (dropped concurrently): false. The DROP savepoint's release Error
    // must propagate.
    @Test
    void dropTableIfExistsRethrowsReleaseErrorWhenDroppedConcurrently() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        final LinkageError releaseError = new LinkageError("release failed");
        // 1: the existence probe's savepoint, 2: the DROP's
        doNothing().doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
        verify(mockConnection, times(2)).releaseSavepoint(savepoint);
        verify(mockConnection).rollback(savepoint);
    }

    @Test
    void dropTableIfExistsAnswersFalseWhenDroppedConcurrentlyAndReleaseFailsWithSqlException() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
        doNothing().doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(any());

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
    }

    // A thrown (not answered) statement failure still carries the release Error as suppressed, and the release Error does not
    // replace it.
    @Test
    void tableExistsKeepsReleaseErrorSuppressedOnThrownProbeFailure() throws SQLException {
        final SQLException probeFailure = new SQLException("permission denied for table users", "42501");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        final LinkageError releaseError = new LinkageError("release failed");
        doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

        final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.tableExists(mockConnection, "users"));
        assertSame(probeFailure, thrown.getCause());
        assertTrue(java.util.Arrays.asList(probeFailure.getSuppressed()).contains(releaseError));
    }

    // ---- skip(): the absolute()-not-supported record

    // The record is kept with the driver's result-set class (a ClassValue of a JDK flag): a result-set class of a discarded
    // (child/webapp) class loader is still recognized while alive, and no longer pins its loader once discarded.
    @Test
    void skipRecordOfChildLoadedResultSetClassDoesNotPinItsLoader() throws Exception {
        final WeakReference<ClassLoader> loader = skipWithChildLoadedResultSetClass();

        for (int attempt = 0; attempt < 50 && loader.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        assertTrue(loader.get() == null, "the absolute()-not-supported record retains the result-set class's loader");
    }

    // Separate frame so JVM local-variable liveness cannot retain the generated class.
    private static WeakReference<ClassLoader> skipWithChildLoadedResultSetClass() throws Exception {
        final AtomicInteger absoluteCalls = new AtomicInteger();
        final InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
            case "getRow" -> 0;
            case "isAfterLast" -> false;
            case "next" -> true;
            case "absolute" -> {
                absoluteCalls.incrementAndGet();
                throw new SQLFeatureNotSupportedException("absolute unsupported");
            }
            default -> throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
        };

        final Class<?> type = new ByteBuddy().subclass(Object.class)
                .implement(ResultSet.class)
                .method(ElementMatchers.isAbstract())
                .intercept(InvocationHandlerAdapter.of(handler))
                .make()
                .load(JdbcUtilProbeReleaseAndSkipRecordTest.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        assertNotSame(JdbcUtilProbeReleaseAndSkipRecordTest.class.getClassLoader(), type.getClassLoader());

        final ResultSet rs = (ResultSet) type.getDeclaredConstructor().newInstance();

        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(type));
        assertEquals(3L, JdbcUtil.skip(rs, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(type));
        assertEquals(1, absoluteCalls.get());

        // Recognized: the next skip iterates without trying absolute() again.
        assertEquals(4L, JdbcUtil.skip(rs, 4L));
        assertEquals(1, absoluteCalls.get());
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSet.class));

        return new WeakReference<>(type.getClassLoader());
    }
}
