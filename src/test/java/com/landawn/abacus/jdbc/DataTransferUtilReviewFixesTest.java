package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Struct;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.ConnectionProxy;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Throwables;

/**
 * Unit tests verifying Stage 2 bug fixes, consistency improvements, performance optimizations,
 * and cleanups in {@link DataTransferUtil}.
 */
class DataTransferUtilReviewFixesTest extends DataTransferUtilTestSupport {

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void sneakyThrow(final Throwable failure) throws X {
        throw (X) failure;
    }

    // ---- 1. exportCsvResolved duplicate/self-cause IOException and raw IOException normalization ----

    @Test
    void exportCsv_recycleSameIOExceptionDoesNotAttachDuplicateSuppressed() throws Exception {
        final IOException writeFailure = new IOException("disk full");
        final Writer alwaysFailingWriter = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw writeFailure;
            }

            @Override
            public void flush() throws IOException {
                throw writeFailure;
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, alwaysFailingWriter));

        assertSame(writeFailure, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length, "must not attach a duplicate UncheckedIOException wrapping the same IOException");
    }

    @Test
    void exportCsv_recycleSameIOExceptionWithAdditionalSuppressedIsPreserved() throws Exception {
        final IOException writeFailure = new IOException("disk full");
        final IllegalStateException extraCleanup = new IllegalStateException("recycle cleanup boom");
        final AtomicInteger writes = new AtomicInteger();
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                if (writes.incrementAndGet() == 1) {
                    throw writeFailure;
                }

                final com.landawn.abacus.exception.UncheckedIOException recycleWrapper = new com.landawn.abacus.exception.UncheckedIOException(writeFailure);
                recycleWrapper.addSuppressed(extraCleanup);
                throw recycleWrapper;
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(writeFailure, thrown.getCause());
        assertEquals(1, thrown.getSuppressed().length);
        final UncheckedIOException suppressed = assertInstanceOf(UncheckedIOException.class, thrown.getSuppressed()[0]);
        assertSame(writeFailure, suppressed.getCause());
        assertEquals(List.of(extraCleanup), List.of(suppressed.getSuppressed()));
    }

    @Test
    void exportCsv_recycleDistinctIOExceptionAfterPrimaryIOFailureIsAttached() throws Exception {
        final IOException primaryIoe = new IOException("write failed");
        final IOException recycleIoe = new IOException("recycle flush failed");
        final AtomicInteger writes = new AtomicInteger();
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw writes.incrementAndGet() == 1 ? primaryIoe : recycleIoe;
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(primaryIoe, thrown.getCause());
        assertEquals(1, thrown.getSuppressed().length);
        final UncheckedIOException suppressed = assertInstanceOf(UncheckedIOException.class, thrown.getSuppressed()[0]);
        assertSame(recycleIoe, suppressed.getCause());
    }

    @Test
    void exportCsv_recycleIOExceptionAfterNonIOPrimaryFailureNormalizedToJavaIoUncheckedIOException() throws Exception {
        final SQLException readFailure = new SQLException("cursor error");
        final IOException flushFailure = new IOException("flush error");
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw flushFailure;
            }

            @Override
            public void flush() throws IOException {
                throw flushFailure;
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenThrow(readFailure);

        final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(readFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        final UncheckedIOException suppressed = assertInstanceOf(UncheckedIOException.class, thrown.getSuppressed()[0]);
        assertSame(flushFailure, suppressed.getCause());
    }

    @Test
    void exportCsv_fatalFlushAfterReadFailureRetainsBothFailures() throws SQLException {
        final SQLException read = new SQLException("cursor error");
        final InternalError fatal = new InternalError("flush error");
        final Writer writer = new java.io.StringWriter() {
            @Override
            public void write(final char[] buffer, final int offset, final int length) {
                throw fatal;
            }
        };
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenThrow(read);

        assertSame(fatal, assertThrows(InternalError.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer)));
        assertEquals(List.of(read), List.of(fatal.getSuppressed()));
    }

    @Test
    void exportCsv_recycleDistinctWrapperOfSameIOExceptionDoesNotAttachDuplicate() throws Exception {
        final IOException sharedCause = new IOException("broken pipe");
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) {
                throw new UncheckedIOException(sharedCause);
            }

            @Override
            public void flush() {
                throw new UncheckedIOException(sharedCause);
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(sharedCause, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length);
    }

    // ---- 2. Null column name / key against null-hostile Dataset.columnNames() ----

    @Test
    void importData_singleNullSelectedColumnWithNullHostileColumnNamesThrowsIllegalArgumentException() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));

        final IllegalArgumentException positional = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, Collections.singletonList(null), mockPreparedStatement));
        assertTrue(positional.getMessage().contains("Column 'null' is not found"), positional.getMessage());

        final IllegalArgumentException builder = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(mockDataset).columns(Collections.singletonList(null)).to(mockPreparedStatement));
        assertTrue(builder.getMessage().contains("Column 'null' is not found"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void importData_singleNullColumnTypeKeyWithNullHostileColumnNamesThrowsIllegalArgumentException() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new HashMap<>();
        typeMap.put(null, Type.of(String.class));

        final IllegalArgumentException positional = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
        assertTrue(positional.getMessage().contains("[null] are not columns"), positional.getMessage());

        final IllegalArgumentException builder = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(mockDataset).columnTypes(typeMap).to(mockPreparedStatement));
        assertTrue(builder.getMessage().contains("[null] are not columns"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void importData_singleEntryColumnTypeMapValidatesMissingAndNullTypeAndBindsValidEntry() throws Exception {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn(7L);
        when(mockDataset.get(0, 1)).thenReturn("Alice");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final Map<String, Type> missingKey = Collections.singletonMap("missing", Type.of(String.class));
        final IllegalArgumentException missingEx = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, missingKey));
        assertTrue(missingEx.getMessage().contains("[missing] are not columns"), missingEx.getMessage());

        final Map<String, Type> nullType = new HashMap<>();
        nullType.put("id", null);
        final IllegalArgumentException nullTypeEx = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, nullType));
        assertTrue(nullTypeEx.getMessage().contains("No Type is specified for dataset column 'id'"), nullTypeEx.getMessage());

        final Map<String, Type> validType = Collections.singletonMap("id", Type.of(Long.class));
        assertEquals(1, DataTransferUtil.importData(mockDataset, mockPreparedStatement, validType));
        verify(mockPreparedStatement).setLong(1, 7L);
        verify(mockPreparedStatement).setString(2, "Alice");
    }

    // ---- 3. unwrapSpringConnectionProxy catches undeclared checked exceptions ----

    @Test
    void isSameConnection_springProxySneakyThrowingSQLExceptionFallsBackToProxyHandle() {
        final SQLException failure = new SQLException("proxy closed");
        final Connection proxy = springProxyThrowingOnUnwrap(failure);

        // Confirm the checked exception escapes getTargetConnection() directly without UndeclaredThrowableException wrapping.
        assertSame(failure, assertThrows(SQLException.class, () -> ((ConnectionProxy) proxy).getTargetConnection()));

        assertFalse(DataTransferUtil.isSameConnection(proxy, mockConnection));
        assertFalse(DataTransferUtil.isSameConnection(mockConnection, proxy));
        assertTrue(DataTransferUtil.isSameConnection(proxy, proxy));
    }

    @Test
    void isSameConnection_springProxySneakyThrowingInterruptedExceptionRestoresInterruptStatus() {
        final InterruptedException failure = new InterruptedException("unwrap interrupted");
        final Connection proxy = springProxyThrowingOnUnwrap(failure);

        // Confirm the checked exception escapes getTargetConnection() directly without UndeclaredThrowableException wrapping.
        assertSame(failure, assertThrows(InterruptedException.class, () -> ((ConnectionProxy) proxy).getTargetConnection()));

        try {
            assertFalse(DataTransferUtil.isSameConnection(proxy, mockConnection));
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored when InterruptedException is caught");
        } finally {
            Thread.interrupted();
        }
    }

    private static Connection springProxyThrowingOnUnwrap(final Throwable failure) {
        return new ThrowingConnectionProxy(failure);
    }

    // Direct ConnectionProxy implementation (not java.lang.reflect.Proxy, which wraps undeclared checked exceptions
    // in UndeclaredThrowableException) so sneaky-thrown checked exceptions exercise catch (Exception e) directly.
    private static final class ThrowingConnectionProxy implements ConnectionProxy {
        private final Throwable failure;

        ThrowingConnectionProxy(final Throwable failure) {
            this.failure = failure;
        }

        @Override
        public Connection getTargetConnection() {
            sneakyThrow(failure);
            return null;
        }

        @Override
        public String toString() {
            return "failing-spring-proxy";
        }

        @Override
        public Statement createStatement() throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql) throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql) throws SQLException {
            return null;
        }

        @Override
        public String nativeSQL(final String sql) throws SQLException {
            return null;
        }

        @Override
        public void setAutoCommit(final boolean autoCommit) throws SQLException {
        }

        @Override
        public boolean getAutoCommit() throws SQLException {
            return false;
        }

        @Override
        public void commit() throws SQLException {
        }

        @Override
        public void rollback() throws SQLException {
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public boolean isClosed() throws SQLException {
            return false;
        }

        @Override
        public DatabaseMetaData getMetaData() throws SQLException {
            return null;
        }

        @Override
        public void setReadOnly(final boolean readOnly) throws SQLException {
        }

        @Override
        public boolean isReadOnly() throws SQLException {
            return false;
        }

        @Override
        public void setCatalog(final String catalog) throws SQLException {
        }

        @Override
        public String getCatalog() throws SQLException {
            return null;
        }

        @Override
        public void setTransactionIsolation(final int level) throws SQLException {
        }

        @Override
        public int getTransactionIsolation() throws SQLException {
            return TRANSACTION_NONE;
        }

        @Override
        public SQLWarning getWarnings() throws SQLException {
            return null;
        }

        @Override
        public void clearWarnings() throws SQLException {
        }

        @Override
        public Statement createStatement(final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public Map<String, Class<?>> getTypeMap() throws SQLException {
            return null;
        }

        @Override
        public void setTypeMap(final Map<String, Class<?>> map) throws SQLException {
        }

        @Override
        public void setHoldability(final int holdability) throws SQLException {
        }

        @Override
        public int getHoldability() throws SQLException {
            return 0;
        }

        @Override
        public Savepoint setSavepoint() throws SQLException {
            return null;
        }

        @Override
        public Savepoint setSavepoint(final String name) throws SQLException {
            return null;
        }

        @Override
        public void rollback(final Savepoint savepoint) throws SQLException {
        }

        @Override
        public void releaseSavepoint(final Savepoint savepoint) throws SQLException {
        }

        @Override
        public Statement createStatement(final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability)
                throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability)
                throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int autoGeneratedKeys) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int[] columnIndexes) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final String[] columnNames) throws SQLException {
            return null;
        }

        @Override
        public Clob createClob() throws SQLException {
            return null;
        }

        @Override
        public Blob createBlob() throws SQLException {
            return null;
        }

        @Override
        public NClob createNClob() throws SQLException {
            return null;
        }

        @Override
        public SQLXML createSQLXML() throws SQLException {
            return null;
        }

        @Override
        public boolean isValid(final int timeout) throws SQLException {
            return false;
        }

        @Override
        public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
        }

        @Override
        public void setClientInfo(final Properties properties) throws SQLClientInfoException {
        }

        @Override
        public String getClientInfo(final String name) throws SQLException {
            return null;
        }

        @Override
        public Properties getClientInfo() throws SQLException {
            return null;
        }

        @Override
        public Array createArrayOf(final String typeName, final Object[] elements) throws SQLException {
            return null;
        }

        @Override
        public Struct createStruct(final String typeName, final Object[] attributes) throws SQLException {
            return null;
        }

        @Override
        public void setSchema(final String schema) throws SQLException {
        }

        @Override
        public String getSchema() throws SQLException {
            return null;
        }

        @Override
        public void abort(final Executor executor) throws SQLException {
        }

        @Override
        public void setNetworkTimeout(final Executor executor, final int milliseconds) throws SQLException {
        }

        @Override
        public int getNetworkTimeout() throws SQLException {
            return 0;
        }

        @Override
        public <T> T unwrap(final Class<T> iface) throws SQLException {
            return null;
        }

        @Override
        public boolean isWrapperFor(final Class<?> iface) throws SQLException {
            return false;
        }
    }

    // ---- 4. generateTableCopySql probe wrapped with savepoint on PostgreSQL ----

    @Test
    void copyTable_postgreSqlProbeFailureRollsBackToSavepointAndReleasesIt() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final Savepoint savepoint = mock(Savepoint.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final SQLException missingTable = new SQLException("relation \"missing_tbl\" does not exist", "42P01");

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.setSavepoint()).thenReturn(savepoint);
        when(sourceConn.prepareStatement("SELECT * FROM missing_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenThrow(missingTable);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> DataTransferUtil.copyTable(sourceConn, "missing_tbl").to(targetConn, "dst_tbl"));

        assertSame(missingTable, thrown.getCause());
        verify(sourceConn).setSavepoint();
        verify(sourceConn).rollback(savepoint);
        verify(sourceConn).releaseSavepoint(savepoint);
        verify(probeStmt).close();
        verifyNoInteractions(targetConn);
    }

    @Test
    void copyTable_postgreSqlProbeSuccessReleasesSavepointWithoutRollback() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        final Savepoint savepoint = mock(Savepoint.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("16");
        when(sourceMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.setSavepoint()).thenReturn(savepoint);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(1);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(targetMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetMd.getDatabaseProductVersion()).thenReturn("16");
        when(targetMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);

        assertEquals(0L, DataTransferUtil.copyTable(sourceConn, "src_tbl").to(targetConn, "dst_tbl"));

        verify(sourceConn).setSavepoint();
        verify(sourceConn, never()).rollback(any(Savepoint.class));
        verify(sourceConn).releaseSavepoint(savepoint);
    }

    @Test
    void copyTable_nonPostgreSqlDoesNotSetSavepointForProbe() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("H2");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(1);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(targetMd.getDatabaseProductName()).thenReturn("H2");
        when(targetMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);

        assertEquals(0L, DataTransferUtil.copyTable(sourceConn, "src_tbl").to(targetConn, "dst_tbl"));
        verify(sourceConn, never()).setSavepoint();
    }

    // ---- 5. TransferBatch.flush uninterruptible inter-batch delay preserves interrupt flag ----

    @Test
    void batchInterval_uninterruptiblePauseCompletesTransferAndPreservesInterruptFlag() throws Exception {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        Thread.currentThread().interrupt();

        try {
            final long imported = DataTransferUtil.importFrom(List.of(1, 2).iterator())
                    .batchSize(1)
                    .batchInterval(Duration.ofMillis(10))
                    .parameterSetter((q, v) -> q.setInt(1, v))
                    .to(mockPreparedStatement);

            assertEquals(2L, imported);
            verify(mockPreparedStatement, times(2)).executeBatch();
            assertTrue(Thread.currentThread().isInterrupted(), "uninterruptible inter-batch pause must restore interrupt status");
        } finally {
            Thread.interrupted();
        }
    }

    // ---- 6. selectSql placeholder validation in copy(...) & eager blank validation in exportCsvFrom(...) ----

    @SuppressWarnings("deprecation")
    @Test
    void copy_rejectsParameterizedAndUnparsableSelectSqlBeforeOpeningResources() {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final String insertSql = "INSERT INTO dst VALUES (?)";
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (q, rs) -> q.setObject(1, rs.getObject(1));

        final List<Executable> parameterizedCopies = List.of(() -> DataTransferUtil.copy(sourceDs, "SELECT id FROM src WHERE id = ?", targetDs, insertSql),
                () -> DataTransferUtil.copy(sourceDs, "SELECT id FROM src WHERE id = :id", 100, targetDs, insertSql, 10),
                () -> DataTransferUtil.copy(sourceDs, "SELECT id FROM src WHERE id = ?", targetDs, insertSql, setter),
                () -> DataTransferUtil.copy(sourceDs, "SELECT id FROM src WHERE id = :id", 100, targetDs, insertSql, 10, 0L, setter),
                () -> DataTransferUtil.copyFrom(sourceDs, "SELECT id FROM src WHERE id = ?").to(targetDs, insertSql),
                () -> DataTransferUtil.copy(sourceConn, "SELECT id FROM src WHERE id = ?", targetConn, insertSql),
                () -> DataTransferUtil.copy(sourceConn, "SELECT id FROM src WHERE id = :id", 100, targetConn, insertSql, 10),
                () -> DataTransferUtil.copy(sourceConn, "SELECT id FROM src WHERE id = ?", targetConn, insertSql, setter),
                () -> DataTransferUtil.copy(sourceConn, "SELECT id FROM src WHERE id = :id", 100, targetConn, insertSql, 10, 0L, setter),
                () -> DataTransferUtil.copyFrom(sourceConn, "SELECT id FROM src WHERE id = :id").to(targetConn, insertSql));

        for (final Executable copyCall : parameterizedCopies) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, copyCall);
            assertTrue(ex.getMessage().contains("'selectSql' must not contain parameter placeholders"), ex.getMessage());
        }

        // Mixed parameter styles fail during ParsedSql.parse before acquiring resources.
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(sourceDs, "SELECT id FROM src WHERE a = ? AND b = :b", targetDs, insertSql));
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(sourceConn, "SELECT id FROM src WHERE a = ? AND b = :b", targetConn, insertSql));

        verifyNoInteractions(sourceDs, targetDs, sourceConn, targetConn);
    }

    @Test
    void exportCsvFrom_rejectsNullAndBlankSelectSqlEagerly() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);

        for (final String badSql : new String[] { null, "", "   ", "\t\n" }) {
            assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsvFrom(ds, badSql));
            assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsvFrom(conn, badSql));
        }

        verifyNoInteractions(ds, conn);
    }

    // ---- 7. Reject directory targets up front in exportCsv(..., File) and CsvExportBuilder.to(File) ----

    @SuppressWarnings("deprecation")
    @Test
    void exportCsv_rejectsDirectoryTargetBeforeDatabaseAccess(@TempDir final Path dir) {
        final File directory = dir.toFile();
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);

        final List<Executable> directoryExports = List.of(() -> DataTransferUtil.exportCsv(ds, "SELECT id FROM users", directory),
                () -> DataTransferUtil.exportCsv(conn, "SELECT id FROM users", directory),
                () -> DataTransferUtil.exportCsv(conn, "SELECT id FROM users", List.of("id"), directory), () -> DataTransferUtil.exportCsv(stmt, directory),
                () -> DataTransferUtil.exportCsv(stmt, List.of("id"), directory), () -> DataTransferUtil.exportCsv(rs, directory),
                () -> DataTransferUtil.exportCsv(rs, List.of("id"), directory), () -> DataTransferUtil.exportCsvFrom(ds, "SELECT id FROM users").to(directory),
                () -> DataTransferUtil.exportCsvFrom(conn, "SELECT id FROM users").to(directory), () -> DataTransferUtil.exportCsvFrom(stmt).to(directory),
                () -> DataTransferUtil.exportCsvFrom(rs).to(directory));

        for (final Executable exportCall : directoryExports) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, exportCall);
            assertTrue(ex.getMessage().contains("'output' must not be a directory"), ex.getMessage());
        }

        verifyNoInteractions(ds, conn, stmt, rs);
    }

    // ---- 8. CopyTableFromDataSource & CopyTableFromConnection fetchSize(int) and batchInterval(Duration) ----

    @Test
    void copyTableBuilders_explicitFetchSizeAndBatchIntervalThreadedThrough() throws Exception {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData pgMd = mock(DatabaseMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final ResultSetMetaData selectRsMd = mock(ResultSetMetaData.class);

        when(sourceDs.getConnection()).thenReturn(sourceConn);
        when(targetDs.getConnection()).thenReturn(targetConn);
        when(sourceConn.getMetaData()).thenReturn(pgMd);
        when(targetConn.getMetaData()).thenReturn(pgMd);
        when(pgMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgMd.getDatabaseProductVersion()).thenReturn("16");
        when(pgMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.getMetaData()).thenReturn(selectRsMd);
        when(selectRsMd.getColumnCount()).thenReturn(1);
        when(selectRs.next()).thenReturn(true, true, false);
        when(selectRs.getObject(1)).thenReturn(1, 2);
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1 });

        final long startNanos = System.nanoTime();
        final long copiedDs = DataTransferUtil.copyTable(sourceDs, "src_tbl")
                .columns(List.of("id"))
                .fetchSize(321)
                .batchSize(1)
                .batchInterval(Duration.ofMillis(25))
                .to(targetDs, "dst_tbl");
        final long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        assertEquals(2L, copiedDs);
        assertTrue(elapsedMillis >= 20L, "expected inter-batch delay, elapsed=" + elapsedMillis + "ms");
        verify(selectStmt).setFetchSize(321);
        verify(insertStmt, times(2)).executeBatch();

        // Explicit fetchSize(0) on CopyTableFromConnection passes 0 unchanged.
        when(selectRs.next()).thenReturn(true, false);
        when(selectRs.getObject(1)).thenReturn(9);
        final long copiedConn = DataTransferUtil.copyTable(sourceConn, "src_tbl")
                .columns(List.of("id"))
                .fetchSize(0)
                .batchSize(10)
                .batchInterval(Duration.ZERO)
                .to(targetConn, "dst_tbl");

        assertEquals(1L, copiedConn);
        verify(selectStmt).setFetchSize(0);
    }

    @Test
    void copyTableBuilders_rejectInvalidFetchSizeAndBatchIntervalBeforeDatabaseAccess() {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").fetchSize(-1).to(targetDs, "dst"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").fetchSize(-1).to(targetConn, "dst"));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));

        verifyNoInteractions(sourceDs, targetDs, sourceConn, targetConn);
    }

    @Test
    void copyTableBuilders_endToEndH2WithFetchSizeAndBatchIntervalAndColumnsSnapshot() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:copy_table_opts_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE src_t (id INT PRIMARY KEY, name VARCHAR(32))");
            stmt.execute("CREATE TABLE dst_t (name VARCHAR(32), id INT PRIMARY KEY)");
            stmt.execute("INSERT INTO src_t VALUES (1, 'a'), (2, 'b'), (3, 'c')");

            final List<String> mutableColumns = new ArrayList<>(List.of("id", "name"));
            final DataTransferUtil.CopyTableFromDataSource dsBuilder = DataTransferUtil.copyTable(ds, "src_t")
                    .columns(mutableColumns)
                    .fetchSize(2)
                    .batchSize(2)
                    .batchInterval(Duration.ofMillis(1));
            // Mutate caller's list after columns() — builder snapshot must be unaffected.
            mutableColumns.add("nonexistent");

            assertEquals(3L, dsBuilder.to(ds, "dst_t"));

            stmt.execute("DELETE FROM dst_t");

            try (Connection srcConn = ds.getConnection();
                 Connection tgtConn = ds.getConnection()) {
                final long copied = DataTransferUtil.copyTable(srcConn, "src_t")
                        .fetchSize(2)
                        .batchSize(1)
                        .batchInterval(Duration.ofMillis(1))
                        .to(tgtConn, "dst_t");
                assertEquals(3L, copied);
            }

            try (ResultSet rs = stmt.executeQuery("SELECT id, name FROM dst_t ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals("a", rs.getString(2));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals("b", rs.getString(2));
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertEquals("c", rs.getString(2));
                assertFalse(rs.next());
            }
        }
    }

    // ---- 9. exportCsvResolved skips checkDateType metadata lookup for ResultSetProxy ----

    @Test
    void exportCsv_resultSetProxySkipsCheckDateTypeStatementLookup() throws Exception {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(42);
        when(mockResultSet.getObject(2)).thenReturn("Alice");

        final ResultSet proxy = ResultSetProxy.wrap(mockResultSet);
        final StringWriter writer = new StringWriter();

        assertEquals(1L, DataTransferUtil.exportCsv(proxy, writer));
        assertEquals("\"id\",\"name\"\n42,\"Alice\"", writer.toString());
        verify(mockResultSet, never()).getStatement();
    }

    // ---- 10. Eager Type[] resolution and empty-map fast path ----

    @SuppressWarnings("rawtypes")
    @Test
    void importData_columnTypeMapResolvesTypesOnceEagerlyAndHandlesEmptyMapDirectly() throws Exception {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1L, "Alice" }, { 2L, "Bob" }, { 3L, "Cara" }, { 4L, "Dan" } });
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1, 1, 1 });

        final Map<String, Type> backing = new LinkedHashMap<>();
        backing.put("id", Type.of(Long.class));
        final Map<String, Type> spyMap = spy(backing);

        assertEquals(4, DataTransferUtil.importData(dataset, mockPreparedStatement, spyMap));

        // Resolve the single entry once, without consulting the caller's key-comparison rules for each column.
        verify(spyMap, times(1)).entrySet();
        verify(spyMap, never()).get(any());
        verify(spyMap, never()).containsKey(any());
        verify(mockPreparedStatement, times(4)).setLong(anyInt(), anyLong());
        verify(mockPreparedStatement, times(4)).setString(anyInt(), anyString());

        // Empty map path binds all columns directly by runtime type without allocating Type[].
        final PreparedStatement emptyMapStmt = mock(PreparedStatement.class);
        when(emptyMapStmt.executeBatch()).thenReturn(new int[] { 1, 1, 1, 1 });
        assertEquals(4, DataTransferUtil.importData(dataset, emptyMapStmt, Collections.emptyMap()));
        verify(emptyMapStmt, times(4)).setLong(anyInt(), anyLong());
        verify(emptyMapStmt, times(4)).setString(anyInt(), anyString());
    }

    // ---- 11. RowImportBuilder single validateConfiguration() pass & null-filter iterator fast path ----

    @Test
    void rowImportBuilder_validatesConfigurationOnceAndSupportsAllSourcesAndTerminals(@TempDir final Path dir) throws Exception {
        final Path csvPath = Files.writeString(dir.resolve("rows.csv"), "id\n1\n2\n", StandardCharsets.UTF_8);
        final AtomicInteger directoryChecks = new AtomicInteger();
        final File countingFile = new File(csvPath.toString()) {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isDirectory() {
                directoryChecks.incrementAndGet();
                return false;
            }
        };
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        final long fromDs = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockDataSource, "INSERT INTO t VALUES (?)");
        assertEquals(2L, fromDs);
        assertEquals(1, directoryChecks.get(), "validateConfiguration must run once for to(DataSource, sql)");

        directoryChecks.set(0);
        final long fromConn = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockConnection, "INSERT INTO t VALUES (?)");
        assertEquals(2L, fromConn);
        assertEquals(1, directoryChecks.get(), "validateConfiguration must run once for to(Connection, sql)");

        directoryChecks.set(0);
        final long fromStmt = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockPreparedStatement);
        assertEquals(2L, fromStmt);
        assertEquals(1, directoryChecks.get(), "validateConfiguration must run once for to(PreparedStatement)");

        // Reader and Iterator sources also work through DataSource, Connection, and PreparedStatement terminals.
        assertEquals(1L,
                DataTransferUtil.importCsvFrom(new java.io.StringReader("id\n7\n"))
                        .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                        .to(mockDataSource, "INSERT INTO t VALUES (?)"));
        assertEquals(1L,
                DataTransferUtil.importCsvFrom(new java.io.StringReader("id\n8\n"))
                        .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                        .to(mockConnection, "INSERT INTO t VALUES (?)"));
        assertEquals(1L,
                DataTransferUtil.importFrom(List.of(9).iterator()).parameterSetter((q, v) -> q.setInt(1, v)).to(mockConnection, "INSERT INTO t VALUES (?)"));
    }

    @SuppressWarnings("deprecation")
    @Test
    void importData_iteratorOverloadAndBuilderUnfilteredWorkWithNullFilterFastPath() throws Exception {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        assertEquals(2L, DataTransferUtil.importData(List.of("a", "b").iterator(), mockPreparedStatement, 10, 0L, (q, s) -> q.setString(1, s)));
        assertEquals(2L,
                DataTransferUtil.importFrom(List.of("c", "d").iterator())
                        .parameterSetter((q, s) -> q.setString(1, s))
                        .to(mockDataSource, "INSERT INTO t VALUES (?)"));

        verify(mockPreparedStatement).setString(1, "a");
        verify(mockPreparedStatement).setString(1, "b");
        verify(mockPreparedStatement).setString(1, "c");
        verify(mockPreparedStatement).setString(1, "d");
        verify(mockPreparedStatement, atLeast(2)).executeBatch();
    }

    // ---- 12. generateSelectSql / generateInsertSql cleanup & empty columnNames rejection ----

    @Test
    void sqlGenerators_rejectEmptyColumnsAndRenderMultiColumnSqlCleanly() throws Throwable {
        final Method selectGen = DataTransferUtil.class.getDeclaredMethod("generateSelectSql", Connection.class, String.class, Collection.class);
        final Method insertGen = DataTransferUtil.class.getDeclaredMethod("generateInsertSql", Connection.class, String.class, Collection.class);
        selectGen.setAccessible(true);
        insertGen.setAccessible(true);

        assertEquals("SELECT id, name, amount FROM src_tbl", selectGen.invoke(null, mockConnection, "src_tbl", List.of("id", "name", "amount")));
        assertEquals("INSERT INTO dst_tbl(id, name, amount) VALUES (?, ?, ?)",
                insertGen.invoke(null, mockConnection, "dst_tbl", List.of("id", "name", "amount")));

        assertThrows(IllegalArgumentException.class, () -> invokeUnwrapped(selectGen, mockConnection, "src_tbl", List.of()));
        assertThrows(IllegalArgumentException.class, () -> invokeUnwrapped(insertGen, mockConnection, "dst_tbl", List.of()));
    }

    private static void invokeUnwrapped(final Method method, final Object... args) throws Throwable {
        try {
            method.invoke(null, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
