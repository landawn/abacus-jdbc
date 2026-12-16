package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.function.Function;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.util.CsvUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;

class DataTransferUtilTest extends DataTransferUtilTestSupport {

    @Test
    public void testExportCsv_MariaDBUsesStreamingFetchSize() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("MariaDB");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn("11.0");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertEquals(0, DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(new StringWriter()));
        verify(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(mockPreparedStatement).setFetchSize(Integer.MIN_VALUE);
        verify(mockPreparedStatement, never()).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
    }

    @Test
    public void testExportCsv_PostgreSQLUsesAutomaticFetchSize() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertEquals(0, DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(new StringWriter()));
        verify(mockPreparedStatement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(mockPreparedStatement, never()).setFetchSize(Integer.MIN_VALUE);
    }

    // Test for resultSetParameterSetter

    @Test
    public void testResultSetParameterSetter() throws SQLException {
        // Setup
        Jdbc.ColumnGetter<String> columnGetter = (rs, columnIndex) -> rs.getString(columnIndex).toUpperCase();

        PreparedQuery preparedQuery = mock(PreparedQuery.class);
        when(mockResultSet.getString(1)).thenReturn("value1");
        when(mockResultSet.getString(2)).thenReturn("value2");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);

        // Execute
        Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(columnGetter);
        assertNotNull(setter);
        setter.accept(preparedQuery, mockResultSet);

        // Verify
        verify(preparedQuery).setObject(1, "VALUE1");
        verify(preparedQuery).setObject(2, "VALUE2");
    }

    @Test
    void resultSetParameterSetterRefreshesTheColumnCountWhenTheResultSetChanges() throws SQLException {
        final PreparedQuery query = mock(PreparedQuery.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData secondMetaData = mock(ResultSetMetaData.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.getString(1)).thenReturn("first");
        when(second.getMetaData()).thenReturn(secondMetaData);
        when(secondMetaData.getColumnCount()).thenReturn(2);
        when(second.getString(1)).thenReturn("second");
        when(second.getString(2)).thenReturn("additional");

        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(ResultSet::getString);
        setter.accept(query, mockResultSet);
        setter.accept(query, second);
        setter.accept(query, second);
        setter.accept(query, mockResultSet);

        verify(query, times(2)).setObject(1, "first");
        verify(query, times(2)).setObject(1, "second");
        verify(query, times(2)).setObject(2, "additional");
        verify(secondMetaData).getColumnCount();
        verify(mockResultSet, never()).getString(2);
    }

    @Test
    public void testResultSetParameterSetter_ZeroColumns() throws SQLException {
        Jdbc.ColumnGetter<String> columnGetter = (rs, columnIndex) -> rs.getString(columnIndex);
        PreparedQuery preparedQuery = mock(PreparedQuery.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0);

        Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(columnGetter);
        assertNotNull(setter);
        setter.accept(preparedQuery, mockResultSet);

        verifyNoInteractions(preparedQuery);
    }

    @Test
    public void testResultSetParameterSetterRejectsNullColumnGetterImmediately() {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.newResultSetParameterSetter(null));
    }

    @Test
    public void testbatchIntervalTooLargeForMillisecondsIsRejectedAsIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyFrom(mockPreparedStatement).batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test
    public void testFluentBuildersAreCanonicalApi() throws NoSuchMethodException {
        assertFalse(DataTransferUtil.class.getMethod("importFrom", Dataset.class).isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.DatasetImportBuilder.class.getMethod("columns", Collection.class).isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.DatasetImportBuilder.class.getMethod("batchInterval", Duration.class).isAnnotationPresent(Deprecated.class));
        assertFalse(
                DataTransferUtil.DatasetImportBuilder.class.getMethod("parameterSetter", Throwables.BiConsumer.class).isAnnotationPresent(Deprecated.class));

        assertTrue(DataTransferUtil.class.getMethod("importData", Dataset.class, Collection.class, Connection.class, String.class, int.class, long.class)
                .isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.class.getMethod("importData", Dataset.class, DataSource.class, String.class).isAnnotationPresent(Deprecated.class));
    }

    @Test
    public void testExportCsv_JsonFieldWriteFailureTranslatedToJavaIoUncheckedIOException() throws Exception {
        final IOException writeFailure = new IOException("disk full");
        final Writer failingWriter = new Writer() {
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
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(Collections.singletonList("x".repeat(16384)));

        final java.io.UncheckedIOException thrown = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, failingWriter));
        assertSame(writeFailure, thrown.getCause());
    }

    // abacus-common attaches cleanup failures to its UncheckedIOException before throwing it. Translating that exception to
    // java.io.UncheckedIOException keeps only its cause, so the failures suppressed on it were lost; those it copied from the
    // cause when it was created stay on the cause and are not repeated.
    @Test
    public void testExportCsv_FailuresSuppressedOnTranslatedUncheckedIOExceptionAreKept() throws Exception {
        final IOException writeFailure = new IOException("disk full");
        final IllegalStateException suppressedOnCause = new IllegalStateException("suppressed on the IOException");
        writeFailure.addSuppressed(suppressedOnCause);
        final com.landawn.abacus.exception.UncheckedIOException wrapped = new com.landawn.abacus.exception.UncheckedIOException(writeFailure);
        final IllegalStateException cleanupFailure = new IllegalStateException("buffer release failed");
        final LinkageError cleanupError = new LinkageError("buffer release failed badly");
        final InterruptedException interrupted = new InterruptedException("release interrupted");
        wrapped.addSuppressed(writeFailure); // A second flush may report the original failure again.
        wrapped.addSuppressed(cleanupFailure);
        wrapped.addSuppressed(cleanupError);
        wrapped.addSuppressed(interrupted);
        assertEquals(Arrays.asList(suppressedOnCause, writeFailure, cleanupFailure, cleanupError, interrupted), Arrays.asList(wrapped.getSuppressed()));

        final boolean[] failed = { false };
        final Writer failingOnceWriter = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) {
                if (!failed[0]) {
                    failed[0] = true;
                    throw wrapped;
                }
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
        when(mockResultSet.getObject(1)).thenReturn("v");

        try {
            final java.io.UncheckedIOException thrown = assertThrows(java.io.UncheckedIOException.class,
                    () -> DataTransferUtil.exportCsv(mockResultSet, failingOnceWriter));
            assertTrue(failed[0]);
            assertSame(writeFailure, thrown.getCause());
            assertEquals(Arrays.asList(cleanupFailure, cleanupError, interrupted), Arrays.asList(thrown.getSuppressed()));
            assertEquals(Arrays.asList(suppressedOnCause), Arrays.asList(thrown.getCause().getSuppressed()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void testExportCsv_RecycleRuntimeFailureSuppressedOnPrimaryFailure() throws Exception {
        final SQLException readFailure = new SQLException("cursor failed");
        final IllegalStateException flushFailure = new IllegalStateException("flush boom");
        final Writer failingFlushWriter = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) {
            }

            @Override
            public void flush() {
                throw flushFailure;
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenThrow(readFailure);

        final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockResultSet, failingFlushWriter));
        assertSame(readFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(flushFailure, thrown.getSuppressed()[0]);
    }

    @Test
    public void testExportCsv_RejectsParameterizedSelectSqlBeforeOpeningResources() throws IOException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final File unusedFile = new File("non_existent_parent_dir_xyz/unused.csv");

        final java.util.List<org.junit.jupiter.api.function.Executable> exports = Arrays.asList(
                () -> DataTransferUtil.exportCsv(ds, "SELECT * FROM users WHERE id = ?", unusedFile),
                () -> DataTransferUtil.exportCsv(ds, "SELECT * FROM users WHERE id = :id", new StringWriter()),
                () -> DataTransferUtil.exportCsv(conn, "SELECT * FROM users WHERE id = ?", Collections.singletonList("id"), unusedFile),
                () -> DataTransferUtil.exportCsv(conn, "SELECT * FROM users WHERE id = :id", new StringWriter()),
                () -> DataTransferUtil.exportCsvFrom(ds, "SELECT * FROM users WHERE id = ?").to(unusedFile),
                () -> DataTransferUtil.exportCsvFrom(conn, "SELECT * FROM users WHERE id = :id").to(new StringWriter()));

        for (final org.junit.jupiter.api.function.Executable export : exports) {
            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, export);
            assertTrue(thrown.getMessage().contains("'selectSql' must not contain parameter placeholders"), thrown.getMessage());
        }

        verifyNoInteractions(ds, conn);
    }

    @Test
    public void testExportCsv_RejectsNullColumnNameAndExportsUnnamedMetadataColumnWithSingleMetadataRead() throws Exception {
        final IllegalArgumentException nullColumnName = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, Arrays.asList("id", null), new StringWriter()));
        assertTrue(nullColumnName.getMessage().contains("'columnNames' must not contain null elements"), nullColumnName.getMessage());
        verify(mockResultSet, never()).getMetaData();

        final File tempFile = File.createTempFile("unnamed_col_export", ".csv");
        tempFile.deleteOnExit();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn(null);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn(null);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("computed");
        when(mockResultSet.getObject(2)).thenReturn(7);

        final long exported = DataTransferUtil.exportCsv(mockResultSet, tempFile);
        assertEquals(1L, exported);
        verify(mockResultSet, times(1)).getMetaData();

        final String content = Files.readString(tempFile.toPath(), StandardCharsets.UTF_8);
        assertTrue(content.contains("computed"), content);
        assertTrue(content.contains("7"), content);

        // The column without a metadata label is exported under an empty header (not "null").
        final String header = content.lines().findFirst().orElseThrow();
        // Header names are written quoted ("","id").
        assertFalse(header.contains("null"), header);
        assertEquals(",id", header.replace("\"", ""), header);
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testImportCsv_NullHeaderParserResultAndMissingOrDirectoryFiles() throws Exception {
        final Function<String, String[]> previousHeaderParser = CsvUtil.getCurrentHeaderParser();
        try {
            CsvUtil.setHeaderParser(line -> null);
            final ParsingException nullHeader = assertThrows(ParsingException.class,
                    () -> DataTransferUtil.importCsv(new StringReader("a,b\n1,2"), row -> true, mockPreparedStatement, 10, 0L, (q, r) -> {
                    }));
            assertTrue(nullHeader.getMessage().contains("CSV header parser returned null for header: a,b"), nullHeader.getMessage());
            verify(mockPreparedStatement, never()).addBatch();
        } finally {
            if (previousHeaderParser == CsvUtil.CSV_HEADER_PARSER) {
                CsvUtil.resetHeaderParser();
            } else {
                CsvUtil.setHeaderParser(previousHeaderParser);
            }
        }

        final File missing = File.createTempFile("missing_import", ".csv");
        final File directory = missing.getParentFile();
        assertTrue(missing.delete());

        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (q, row) -> q.setString(1, row[0]);

        assertThrows(java.io.UncheckedIOException.class, () -> DataTransferUtil.importCsv(missing, ds, "INSERT INTO t VALUES (?)", setter));
        assertThrows(java.io.UncheckedIOException.class, () -> DataTransferUtil.importCsv(missing, conn, "INSERT INTO t VALUES (?)", 10, 0L, setter));
        assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.importCsvFrom(missing).parameterSetter(setter).to(ds, "INSERT INTO t VALUES (?)"));
        assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.importCsvFrom(missing).parameterSetter(setter).to(conn, "INSERT INTO t VALUES (?)"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(directory, row -> true, stmt, 10, 0L, setter));

        verifyNoInteractions(ds, conn, stmt);
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testDataSourceReleaseFailureIsSuppressedOnPrimaryTransferFailure() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final SQLException primary1 = new SQLException("prepare failed 1");
        final SQLException primary2 = new SQLException("prepare failed 2");
        final LinkageError closeFailure = new LinkageError("release failed");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("INSERT INTO t VALUES (?)")).thenThrow(primary1, primary2);
        doThrow(closeFailure).when(conn).close();

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final SQLException importFailure = assertThrows(SQLException.class,
                    () -> DataTransferUtil.importData(Dataset.empty(), ds, "INSERT INTO t VALUES (?)"));
            assertSame(primary1, importFailure);
            assertEquals(1, importFailure.getSuppressed().length);
            assertSame(closeFailure, importFailure.getSuppressed()[0]);

            final SQLException builderFailure = assertThrows(SQLException.class,
                    () -> DataTransferUtil.importFrom(Collections.singletonList("x").iterator())
                            .parameterSetter((q, v) -> q.setString(1, v))
                            .to(ds, "INSERT INTO t VALUES (?)"));
            assertSame(primary2, builderFailure);
            assertEquals(1, builderFailure.getSuppressed().length);
            assertSame(closeFailure, builderFailure.getSuppressed()[0]);
        });
    }

    @Test
    public void testCopyAllColumnsTable_ProbesMetadataOnceAndRejectsZeroColumns() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("H2");
        when(sourceMd.getIdentifierQuoteString()).thenReturn("\"");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(targetMd.getDatabaseProductName()).thenReturn("H2");
        when(targetMd.getIdentifierQuoteString()).thenReturn("\"");
        when(targetMd.getDatabaseProductVersion()).thenReturn("2.2");

        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(2);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(probeRsMd.getColumnLabel(2)).thenReturn("name");

        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        when(sourceConn.prepareStatement("SELECT id, name FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id, name) VALUES (?, ?)")).thenReturn(insertStmt);

        final long copied = DataTransferUtil.copy(sourceConn, targetConn, "src_tbl", "dst_tbl");
        assertEquals(0L, copied);
        verify(sourceConn, times(1)).prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2");

        when(probeRsMd.getColumnCount()).thenReturn(0);
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(sourceConn, targetConn, "src_tbl", "dst_tbl"));
    }

    /** Wraps a real connection; close() closes it and then throws {@code closeFailure} (if not {@code null}). */
    private static Connection closeFailingConnection(final Connection real, final Throwable closeFailure, final boolean[] closed) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        real.close();
                        closed[0] = true;

                        if (closeFailure != null) {
                            throw closeFailure;
                        }

                        return null;
                    }

                    try {
                        return method.invoke(real, args);
                    } catch (final java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    public void testCopyBetweenDataSources_CopyFailsAndSourceCloseErrors_TargetStillClosedAndErrorSuppressed() throws Exception {
        try (Connection anchorSource = java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_src_fail", "sa", "");
             Connection anchorTarget = java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_tgt_fail", "sa", "");
             java.sql.Statement stmt = anchorSource.createStatement()) {
            stmt.execute("CREATE TABLE src_values (id INT)");
            stmt.execute("INSERT INTO src_values VALUES (1)");
            // No target table: the copy fails.

            final LinkageError sourceCloseError = new LinkageError("source close failed");
            final boolean[] sourceClosed = { false };
            final boolean[] targetClosed = { false };
            final DataSource sourceDs = mock(DataSource.class);
            final DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(
                    closeFailingConnection(java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_src_fail", "sa", ""), sourceCloseError, sourceClosed));
            when(targetDs.getConnection())
                    .thenReturn(closeFailingConnection(java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_tgt_fail", "sa", ""), null, targetClosed));

            JdbcUtil.runIgnoringSpringTransaction(() -> {
                final Exception copyFailure = assertThrows(Exception.class, () -> DataTransferUtil.copy(sourceDs, targetDs, "src_values", "tgt_values", 10));
                assertFalse(copyFailure instanceof IllegalStateException, String.valueOf(copyFailure));
                assertTrue(Arrays.asList(copyFailure.getSuppressed()).contains(sourceCloseError), Arrays.toString(copyFailure.getSuppressed()));
            });

            assertTrue(sourceClosed[0]);
            assertTrue(targetClosed[0], "the target connection must be released even though the source release failed");
        }
    }

    @ParameterizedTest(name = "source close throws Error = {0}, target close throws Error = {1}")
    @CsvSource({ "true, false", "false, true", "true, true" })
    void copyBetweenDataSources_successfulCopy_releasesBothConnectionsAndKeepsCloseErrors(final boolean sourceCloseThrowsError,
            final boolean targetCloseThrowsError) throws Exception {
        try (Connection anchorSource = java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_src_ok", "sa", "");
             Connection anchorTarget = java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_tgt_ok", "sa", "");
             java.sql.Statement sourceStmt = anchorSource.createStatement();
             java.sql.Statement targetStmt = anchorTarget.createStatement()) {
            sourceStmt.execute("CREATE TABLE src_values (id INT)");
            sourceStmt.execute("INSERT INTO src_values VALUES (1), (2)");
            targetStmt.execute("CREATE TABLE tgt_values (id INT)");

            final LinkageError sourceCloseError = new LinkageError("source close failed");
            final LinkageError targetCloseError = new LinkageError("target close failed");
            final Throwable targetCloseFailure = targetCloseThrowsError ? targetCloseError : new IllegalStateException("target close failed");
            final boolean[] sourceClosed = { false };
            final boolean[] targetClosed = { false };
            final DataSource sourceDs = mock(DataSource.class);
            final DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(closeFailingConnection(java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_src_ok", "sa", ""),
                    sourceCloseThrowsError ? sourceCloseError : null, sourceClosed));
            when(targetDs.getConnection()).thenReturn(
                    closeFailingConnection(java.sql.DriverManager.getConnection("jdbc:h2:mem:p4_release_tgt_ok", "sa", ""), targetCloseFailure, targetClosed));

            JdbcUtil.runIgnoringSpringTransaction(() -> {
                final LinkageError thrown = assertThrows(LinkageError.class, () -> DataTransferUtil.copy(sourceDs, targetDs, "src_values", "tgt_values", 10));
                assertSame(sourceCloseThrowsError ? sourceCloseError : targetCloseError, thrown);
                assertArrayEquals(sourceCloseThrowsError && targetCloseThrowsError ? new Throwable[] { targetCloseError } : new Throwable[0],
                        thrown.getSuppressed());
            });

            assertTrue(sourceClosed[0]);
            assertTrue(targetClosed[0], "the target connection must be released after copying");

            try (ResultSet rows = targetStmt.executeQuery("SELECT COUNT(*) FROM tgt_values")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }
}
