package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import javax.sql.DataSource;
import javax.sql.RowSet;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.BufferedCsvWriter;
import com.landawn.abacus.util.Objectory;

class DataTransferCsvExportTest extends DataTransferUtilTestSupport {

    @Test
    @Tag("integration")
    void connectionExportRoundTripsQuotedAndMultilineValues(@TempDir final Path directory) throws Exception {
        final File file = directory.resolve("rows.csv").toFile();
        final List<String> labels = List.of("one, two", "a \"quoted\" value", "line\nbreak", "", "text \\ \u03b2");
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:")) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE source_rows(id INT GENERATED ALWAYS AS IDENTITY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "CREATE TABLE restored(id INT PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeBatchUpdate(conn, "INSERT INTO source_rows(label) VALUES (?)", labels);

            assertEquals(labels.size(), DataTransferUtil.exportCsv(conn, "SELECT id, label FROM source_rows ORDER BY id", file));
            assertFalse(conn.isClosed());
            assertEquals(labels.size(),
                    DataTransferUtil.importCsvFrom(file)
                            .parameterSetter((query, row) -> query.setInt(1, Integer.parseInt(row[0])).setString(2, row[1]))
                            .batchSize(2)
                            .to(conn, "INSERT INTO restored VALUES (?, ?)"));
            assertEquals(labels, JdbcUtil.prepareQuery(conn, "SELECT label FROM restored ORDER BY id").list(String.class));
        }
    }

    @Test
    void statementExportToFile_keepsResultSetOrderAndLeavesStatementOpen(@TempDir final Path directory) throws Exception {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        when(mockResultSet.getObject(2)).thenReturn("seven");
        final Path file = directory.resolve("selected.csv");

        assertEquals(1L, DataTransferUtil.exportCsvFrom(mockPreparedStatement).columns(List.of("name", "id")).to(file.toFile()));
        assertEquals("id,name\n7,seven", Files.readString(file).replace("\"", ""));
        verify(mockResultSet).close();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    void statementExportUsesColumnsSelectedBeforeExecution(@TempDir final Path directory) throws Exception {
        final List<String> columns = new ArrayList<>(List.of("id"));
        when(mockPreparedStatement.executeQuery()).thenAnswer(invocation -> {
            columns.clear();
            return mockResultSet;
        });
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("notes");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        final Path file = directory.resolve("selected.csv");

        assertEquals(1, DataTransferUtil.exportCsv(mockPreparedStatement, columns, file.toFile()));
        assertEquals("id\n7", Files.readString(file).replace("\"", ""));
        verify(mockResultSet, never()).getObject(2);
    }

    @Test
    void resultSetMetadataCannotChangeTheRequestedProjection() throws SQLException {
        final List<String> columns = new ArrayList<>(List.of("id"));
        when(mockResultSet.getMetaData()).thenAnswer(invocation -> {
            columns.clear();
            return mockResultSetMetaData;
        });
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("notes");
        final StringWriter output = new StringWriter();

        assertEquals(0, DataTransferUtil.exportCsv(mockResultSet, columns, output));
        assertEquals("id\n", output.toString().replace("\"", ""));
    }

    @SuppressWarnings("deprecation")
    @ParameterizedTest
    @ValueSource(strings = { "builder", "connection", "statement", "resultSet" })
    void checkingTheOutputFileCannotExpandTheSelectedColumns(final String route, @TempDir final Path directory) throws Exception {
        final List<String> columns = new ArrayList<>(List.of("id"));
        final var builder = DataTransferUtil.exportCsvFrom(mockResultSet).columns(columns);
        final File output = new File(directory.resolve("selected.csv").toString()) {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isDirectory() {
                columns.clear();
                builder.columns(null);
                return false;
            }
        };
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("notes");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);

        final long rows = switch (route) {
            case "builder" -> builder.to(output);
            case "connection" -> DataTransferUtil.exportCsv(mockConnection, "SELECT id, notes FROM source_rows", columns, output);
            case "statement" -> DataTransferUtil.exportCsv(mockPreparedStatement, columns, output);
            case "resultSet" -> DataTransferUtil.exportCsv(mockResultSet, columns, output);
            default -> throw new AssertionError(route);
        };

        assertEquals(1, rows);
        assertEquals("id\n7", Files.readString(output.toPath()).replace("\"", ""));
        verify(mockResultSet, never()).getObject(2);
    }

    @Test
    void automaticFetchHintsAreIndependentAndRespectTheStatementRowLimit() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        when(mockPreparedStatement.getMaxRows()).thenReturn(1);
        Mockito.doThrow(new SQLFeatureNotSupportedException()).when(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        Mockito.doThrow(new UnsupportedOperationException()).when(mockPreparedStatement).setFetchSize(1);

        final StringWriter output = new StringWriter();
        assertEquals(1, DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(output));
        assertEquals("id\n7", output.toString().replace("\"", ""));
        verify(mockPreparedStatement).setFetchSize(1);
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void automaticFetchHintPropagatesDriverFailuresOtherThanUnsupported() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        final SQLException failure = new SQLException("connection closed");
        Mockito.doThrow(failure).when(mockPreparedStatement).setFetchSize(anyInt());

        assertSame(failure,
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(new StringWriter())));
        verify(mockPreparedStatement, never()).executeQuery();
        verify(mockPreparedStatement).close();
    }

    @Test
    void sparseProjectionResolvesEachLabelOnceAndStopsAfterTheLastMatch() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1000);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("unused");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(4)).thenReturn("amount");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(2)).thenReturn(1, 2);
        when(mockResultSet.getObject(4)).thenReturn(10, 20);

        final StringWriter csv = new StringWriter();
        assertEquals(2, DataTransferUtil.exportCsvFrom(mockResultSet).columns(List.of("amount", "id", "id")).to(csv));
        assertEquals("id,amount\n1,10\n2,20", csv.toString().replace("\"", ""));
        verify(mockResultSetMetaData, never()).getColumnLabel(5);
        verify(mockResultSet, never()).getObject(1);
        verify(mockResultSet, never()).getObject(3);
    }

    // Tests for exportCsv methods

    @Test
    public void testExportCSVToFileWithDataSource() throws SQLException, IOException {
        // Setup
        File tempFile = File.createTempFile("export", ".csv");
        tempFile.deleteOnExit();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("col2");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val3");
        when(mockResultSet.getObject(2)).thenReturn("val2", "val4");

        String querySql = "SELECT * FROM test_table";

        // Execute
        long result = DataTransferUtil.exportCsv(mockDataSource, querySql, tempFile);

        // Verify
        assertEquals(2, result);
        assertTrue(tempFile.exists());
        verify(mockDataSource).getConnection();
    }

    @Test
    public void testExportCSVToFileWithSelectedColumns() throws SQLException, IOException {
        // Setup
        File tempFile = File.createTempFile("export", ".csv");
        tempFile.deleteOnExit();
        Collection<String> selectColumnNames = Arrays.asList("col1");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("col2");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        String querySql = "SELECT * FROM test_table";

        // Execute
        long result = DataTransferUtil.exportCsv(mockConnection, querySql, selectColumnNames, tempFile);

        // Verify
        assertEquals(1, result);
        assertTrue(tempFile.exists());
    }

    @Test
    public void testExportCSVToWriter() throws SQLException, IOException {
        // Setup
        Writer writer = new StringWriter();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2");

        // Execute
        long result = DataTransferUtil.exportCsv(mockResultSet, writer);

        // Verify
        assertEquals(2, result);
        String csvContent = writer.toString();
        assertTrue(csvContent.contains("col1"));
        assertTrue(csvContent.contains("val1"));
        assertTrue(csvContent.contains("val2"));
    }

    @Test
    public void testExportCsv_HeterogeneousColumnValuesKeepTheirRuntimeTypes() throws Exception {
        final Writer writer = new StringWriter();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(42, "forty-two");

        final long result = DataTransferUtil.exportCsv(mockResultSet, writer);

        assertEquals(2, result);
        assertTrue(writer.toString().contains("42"));
        assertTrue(writer.toString().contains("forty-two"));
        // The old implementation cached IntegerType from row one and called getInt for row two,
        // coercing a later String (or any other runtime type) through the first row's getter.
        verify(mockResultSet, never()).getInt(1);
    }

    @Test
    public void testExportCsv_FileOpenDoesNotUseRacyExistsThenCreateCheck() throws Exception {
        final File actualOutput = File.createTempFile("data-transfer-race", ".csv");
        actualOutput.deleteOnExit();
        final File output = new File(actualOutput.getPath()) {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean exists() {
                throw new AssertionError("export must not perform a separate existence check");
            }

            @Override
            public boolean createNewFile() throws IOException {
                throw new AssertionError("opening the writer must create the file atomically");
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(false);

        assertEquals(0, DataTransferUtil.exportCsv(mockResultSet, output));
        assertTrue(actualOutput.length() > 0, "the CSV header should have been written");
    }

    @Test
    public void testExportCSVWithNullValues() throws SQLException, IOException {
        // Setup
        Writer writer = new StringWriter();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("col2");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");
        when(mockResultSet.getObject(2)).thenReturn(null);

        // Execute
        long result = DataTransferUtil.exportCsv(mockResultSet, writer);

        // Verify
        assertEquals(1, result);
        String csvContent = writer.toString();
        assertTrue(csvContent.contains("null"));
    }

    // Class documentation, "CSV records": a binary value is written as the list of its byte values, the header is
    // followed by a line feed, data rows are separated by one and the last row is not followed by one.
    @Test
    @Tag("integration")
    void exportCsv_binaryValuesAndRecordTerminators_followTheDocumentedFormat() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:")) {
            final StringWriter rows = new StringWriter();

            assertEquals(2, DataTransferUtil.exportCsv(conn, "SELECT X'0102' AS bin, CAST(X'03' AS BLOB) AS lob FROM SYSTEM_RANGE(1, 2)", rows));
            assertEquals("\"BIN\",\"LOB\"\n\"[1, 2]\",\"[3]\"\n\"[1, 2]\",\"[3]\"", rows.toString());

            final StringWriter headerOnly = new StringWriter();

            assertEquals(0, DataTransferUtil.exportCsv(conn, "SELECT 1 AS id WHERE 1 = 0", headerOnly));
            assertEquals("\"ID\"\n", headerOnly.toString());
        }
    }

    @Test
    public void testExportCSVWithEmptySelectedColumnsExportsAllColumns() throws SQLException, IOException {
        Writer writer = new StringWriter();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("col2");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");
        when(mockResultSet.getObject(2)).thenReturn("val2");

        long result = DataTransferUtil.exportCsv(mockResultSet, List.of(), writer);

        assertEquals(1, result);
        String csvContent = writer.toString();
        assertTrue(csvContent.contains("col1"));
        assertTrue(csvContent.contains("col2"));
        assertTrue(csvContent.contains("val1"));
        assertTrue(csvContent.contains("val2"));
    }

    @Test
    public void testExportCSVWithInvalidColumn() throws SQLException, IOException {
        // Setup
        Writer writer = new StringWriter();
        Collection<String> selectColumnNames = Arrays.asList("invalid_column");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");

        // Execute & Verify
        assertThrows(IllegalArgumentException.class, () -> {
            DataTransferUtil.exportCsv(mockResultSet, selectColumnNames, writer);
        });
    }

    // BUG FIX: the deprecated exportCsv(stmt, columnNames, File) overload executed the SELECT before
    // validating the output file, so a null output wasted a full query execution and failed late.
    // The output must be validated before any database work.
    @Test
    @Tag("2025")
    public void testExportCsvToNullFile_FailsFastWithoutExecutingQuery() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockPreparedStatement, null, (File) null));

        verify(mockPreparedStatement, never()).executeQuery();
    }

    // Same fail-fast contract for exportCsv(conn, selectSql, Writer): a null Writer must be rejected
    // before the SELECT is prepared/executed, matching the File-target overloads.
    @Test
    @Tag("2025")
    public void testExportCsvToNullWriter_FailsFastWithoutPreparingStatement() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT col1 FROM t", (Writer) null));

        verify(mockConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
    }

    // Recycling the internal CSV writer flushes its buffer to the destination again; the second write failure used to
    // escape from the finally block as abacus-common's UncheckedIOException (not a java.io.UncheckedIOException),
    // replacing the declared java.io.UncheckedIOException.
    @Test
    public void testExportCsv_WriterFailureIsReportedAsDeclaredJavaIoUncheckedIOException() throws Exception {
        final IOException writeFailure = new IOException("disk full");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("x");

        final java.io.UncheckedIOException e = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, newAlwaysFailingWriter(writeFailure)));

        assertTrue(e.getCause() == writeFailure);
    }

    @Test
    void exportCsv_wrapperWithoutAnExposedCauseRemainsInTheExceptionChain() throws SQLException {
        final var wrapper = Mockito.mock(com.landawn.abacus.exception.UncheckedIOException.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenThrow(wrapper);

        final java.io.UncheckedIOException thrown = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, new StringWriter()));

        assertSame(wrapper, thrown.getCause().getCause());
        verify(mockResultSet, never()).close();
    }

    // A failure reading the ResultSet must not be replaced by the writer failure raised while recycling the CSV writer.
    @Test
    public void testExportCsv_ResultSetFailureIsNotMaskedByWriterFailureWhileRecycling() throws Exception {
        final SQLException readFailure = new SQLException("read failed");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenThrow(readFailure);

        final SQLException e = assertThrows(SQLException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, newAlwaysFailingWriter(new IOException("disk full"))));

        assertTrue(e == readFailure);
        assertEquals(1, e.getSuppressed().length);
    }

    // The recycling tests let the row source fail while the header is still buffered: output that already failed to be
    // written is not written again.

    // A destination that throws the primary failure itself makes recycling fail with the same exception instance; it must be rethrown as is, not turned into the
    // IllegalArgumentException of a self-suppression.
    @Test
    public void testExportCsv_WriterRethrowingSameRuntimeExceptionWhileRecyclingIsNotSelfSuppressed() throws Exception {
        final IllegalStateException writeFailure = new IllegalStateException("closed");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenThrow(writeFailure);

        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) {
                throw writeFailure;
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertTrue(e == writeFailure);
        assertEquals(0, e.getSuppressed().length);
    }

    @Test
    void aFailedWriteIsNotRepeatedAndItsInterruptionDoesNotSetTheFlag() throws Exception {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("x");
        final Writer writer = Mockito.mock(Writer.class);
        final UncheckedInterruptedException failure = new UncheckedInterruptedException(new InterruptedException());
        Mockito.doThrow(failure).when(writer).write(ArgumentMatchers.any(char[].class), anyInt(), anyInt());

        try {
            assertSame(failure, assertThrows(UncheckedInterruptedException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer)));
            // Writing the same output again could duplicate the part that the destination already took.
            verify(writer).write(ArgumentMatchers.any(char[].class), anyInt(), anyInt());
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // exportCsv(PreparedStatement, File) - delegates to column-filtering version (line 2012-2013)
    @Test
    public void testExportCsvFromPreparedStatementToFile() throws SQLException, IOException {
        File tempFile = File.createTempFile("export_ps", ".csv");
        tempFile.deleteOnExit();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1");

        long result = DataTransferUtil.exportCsv(mockPreparedStatement, tempFile);

        assertEquals(1, result);
        assertTrue(tempFile.exists());
        verify(mockPreparedStatement).executeQuery();
    }

    // exportCsv(ResultSet, File) - delegates to column-filtering version (line 2087-2088)
    @Test
    public void testExportCsvFromResultSetToFile() throws SQLException, IOException {
        File tempFile = File.createTempFile("export_rs", ".csv");
        tempFile.deleteOnExit();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(42);

        long result = DataTransferUtil.exportCsv(mockResultSet, tempFile);

        assertEquals(1, result);
        assertTrue(tempFile.exists());
    }

    // exportCsv(DataSource, String, Writer) - delegates to Connection version (line 2164-2172)
    @Test
    public void testExportCsvFromDataSourceToWriter() throws SQLException, IOException {
        Writer writer = new StringWriter();

        when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(mockPreparedStatement);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn("data");

        long result = DataTransferUtil.exportCsv(mockDataSource, "SELECT col1 FROM t", writer);

        assertEquals(1, result);
        assertTrue(writer.toString().contains("col1"));
        verify(mockDataSource).getConnection();
    }

    // exportCsv(Connection, String, Writer) - parses SQL, creates stmt, exports (line 2207-2221)
    @Test
    public void testExportCsvFromConnectionToWriter() throws SQLException, IOException {
        Writer writer = new StringWriter();

        when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(mockPreparedStatement);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("name");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("age");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("Alice", "Bob");
        when(mockResultSet.getObject(2)).thenReturn(30, 25);

        long result = DataTransferUtil.exportCsv(mockConnection, "SELECT name, age FROM users", writer);

        assertEquals(2, result);
        String csv = writer.toString();
        assertTrue(csv.contains("name"));
        assertTrue(csv.contains("age"));
    }

    // Statements and result sets opened by an export are closed as by try-with-resources, as the File overloads already
    // did: a close failure after an otherwise successful export propagates instead of being logged and dropped.
    @Test
    public void testExportCsv_OwnedStatementCloseFailurePropagatesForWriterTargets() throws Exception {
        final SQLException closeFailure = new SQLException("statement close failed");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(false);
        Mockito.doThrow(closeFailure).when(mockPreparedStatement).close();

        assertSame(closeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT id FROM t", new StringWriter())));
        assertSame(closeFailure,
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM t").to(new StringWriter())));
        assertSame(closeFailure,
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT id FROM t").to(new StringWriter())));
    }

    @Test
    public void testExportCsv_OwnedStatementCloseFailureIsSuppressedOnPrimaryFailure() throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final SQLException closeFailure = new SQLException("statement close failed");

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenThrow(readFailure);
        Mockito.doThrow(closeFailure).when(mockPreparedStatement).close();

        final SQLException e = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT id FROM t", new StringWriter()));

        assertSame(readFailure, e);
        assertTrue(Arrays.asList(e.getSuppressed()).contains(closeFailure));
    }

    @Test
    public void testExportCsv_ResultSetOpenedFromCallerStatementCloseFailurePropagates() throws Exception {
        final SQLException closeFailure = new SQLException("result set close failed");
        final File tempFile = File.createTempFile("export_rs_close", ".csv");
        tempFile.deleteOnExit();

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(false);
        Mockito.doThrow(closeFailure).when(mockResultSet).close();

        assertSame(closeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockPreparedStatement, tempFile)));
        assertSame(closeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockPreparedStatement).to(new StringWriter())));
        verify(mockPreparedStatement, never()).close();
        // The File path through a Connection closes its own statement normally; the result-set failure still surfaces.
        assertSame(closeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT id FROM t", tempFile)));
    }

    @Test
    @Tag("2025")
    public void testExportCsvFromResultSet_NullOutputIsRejectedBeforeReadingMetadata() throws SQLException {
        // The output check is free; resolveExportColumns() is a driver metadata round-trip, so the cheap
        // argument check must come first.
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockResultSet, Arrays.asList("col1"), (File) null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockResultSet, Arrays.asList("col1"), (Writer) null));

        verify(mockResultSet, never()).getMetaData();
    }

    // Blank select SQL is rejected before a connection is checked out of the data source.
    @Test
    public void testExportCsvFromDataSource_BlankSqlRejectedBeforeConnectionAcquired() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockDataSource, "   ", new StringWriter()));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsvFrom(mockDataSource, "   ").to(new StringWriter()));

        verify(mockDataSource, never()).getConnection();
    }

    // Class doc: a caller-supplied Writer is never closed, and is flushed before a successful export returns (the export
    // writes through a pooled buffer, so without that flush the tail of the output would only reach the Writer later).
    @Test
    public void testExportCsv_CallerSuppliedWriterIsFlushedBeforeReturnAndNotClosed() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2", "val1", "val2", "val1", "val2");

        when(mockResultSet.next()).thenReturn(true, true, false);
        final RecordingWriter fromResultSet = new RecordingWriter();
        assertEquals(2, DataTransferUtil.exportCsv(mockResultSet, fromResultSet));
        fromResultSet.assertFlushedCompletelyAndOpen();

        when(mockResultSet.next()).thenReturn(true, true, false);
        final RecordingWriter fromConnection = new RecordingWriter();
        assertEquals(2, DataTransferUtil.exportCsv(mockConnection, "SELECT col1 FROM t", fromConnection));
        fromConnection.assertFlushedCompletelyAndOpen();

        when(mockResultSet.next()).thenReturn(true, true, false);
        final RecordingWriter fromBuilder = new RecordingWriter();
        assertEquals(2, DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT col1 FROM t").to(fromBuilder));
        fromBuilder.assertFlushedCompletelyAndOpen();
    }

    @Test
    void exportCsv_callerSuppliedCsvBufferRemainsUsableAfterExport() throws SQLException, IOException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2");

        final RecordingWriter destination = new RecordingWriter();
        final BufferedCsvWriter writer = Objectory.createBufferedCsvWriter(destination);
        try {
            assertEquals(2, DataTransferUtil.exportCsvFrom(mockResultSet).to(writer));
            destination.assertFlushedCompletelyAndOpen();

            writer.write("\ncontinued");
            writer.flush();
            assertTrue(destination.contentAtLastFlush.endsWith("\ncontinued"), destination.contentAtLastFlush);
            verify(mockResultSet, never()).close();
        } finally {
            Objectory.recycle(writer);
        }
    }

    /**
     * A Writer that records what had been written to it when it was last flushed, and whether it was closed.
     */
    private static final class RecordingWriter extends Writer {
        private final StringBuilder content = new StringBuilder();
        private String contentAtLastFlush = null;
        private boolean closed = false;

        @Override
        public void write(final char[] cbuf, final int off, final int len) {
            content.append(cbuf, off, len);
        }

        @Override
        public void flush() {
            contentAtLastFlush = content.toString();
        }

        @Override
        public void close() {
            closed = true;
        }

        void assertFlushedCompletelyAndOpen() {
            final String csv = content.toString();
            assertTrue(csv.contains("col1") && csv.contains("val1") && csv.contains("val2"), csv);
            assertEquals(csv, contentAtLastFlush, "the Writer must have been flushed after the last write");
            assertFalse(closed, "the caller-supplied Writer must not be closed");
        }
    }

    /**
     * A Writer whose every write fails, as a full disk or a closed socket would.
     */
    private static Writer newAlwaysFailingWriter(final IOException writeFailure) {
        return new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw writeFailure;
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    // ===== Writer Translation, Recycle & Suppressed Failure Handling =====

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

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, failingWriter));
        assertSame(writeFailure, thrown.getCause());
    }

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
            final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, failingOnceWriter));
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
        when(mockResultSet.getObject(1)).thenThrow(new com.landawn.abacus.exception.UncheckedIOException(writeFailure));

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, alwaysFailingWriter));

        assertSame(writeFailure, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length, "must not attach a duplicate UncheckedIOException wrapping the same IOException");
    }

    @Test
    void exportCsv_recycleSameIOExceptionWithAdditionalSuppressedIsPreserved() throws Exception {
        final IOException writeFailure = new IOException("disk full");
        final IllegalStateException extraCleanup = new IllegalStateException("recycle cleanup boom");
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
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
        when(mockResultSet.getObject(1)).thenThrow(new com.landawn.abacus.exception.UncheckedIOException(writeFailure));

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(writeFailure, thrown.getCause());
        assertEquals(1, thrown.getSuppressed().length);
        final UncheckedIOException suppressed = assertInstanceOf(UncheckedIOException.class, thrown.getSuppressed()[0]);
        assertSame(writeFailure, suppressed.getCause());
        assertEquals(List.of(extraCleanup), List.of(suppressed.getSuppressed()));
    }

    @Test
    void exportCsv_recycleDistinctIOExceptionAfterPrimaryIOFailureIsAttached() throws Exception {
        final IOException primaryIoe = new IOException("read failed");
        final IOException recycleIoe = new IOException("recycle flush failed");
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw recycleIoe;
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
        when(mockResultSet.getObject(1)).thenThrow(new com.landawn.abacus.exception.UncheckedIOException(primaryIoe));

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
        final Writer writer = new StringWriter() {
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
        when(mockResultSet.getObject(1)).thenThrow(new com.landawn.abacus.exception.UncheckedIOException(sharedCause));

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));

        assertSame(sharedCause, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length);
    }

    @Test
    public void exportCsvWritesNullMarkerAndLeavesWriterOpen() throws Exception {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("ID");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("NAME");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        when(mockResultSet.getObject(2)).thenReturn(null);

        final RecordingWriter writer = new RecordingWriter();
        final long exported = DataTransferUtil.exportCsv(mockResultSet, writer);

        assertEquals(1, exported);
        assertEquals("\"ID\",\"NAME\"\n7,null", writer.content.toString());
        assertEquals("\"ID\",\"NAME\"\n7,null", writer.contentAtLastFlush, "writer must be flushed before exportCsv returns");
        assertFalse(writer.closed, "caller-supplied writer must not be closed by exportCsv");
    }

    // ===== Export Columns Validation, Metadata & ResultSetProxy =====

    private static final List<String> COLUMNS_WITH_NULL = Arrays.asList("id", null);

    @Test
    public void testExportCsv_RejectsNullColumnNameAndExportsUnnamedMetadataColumnWithSingleMetadataRead() throws Exception {
        final IllegalArgumentException nullColumnName = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsv(mockResultSet, COLUMNS_WITH_NULL, new StringWriter()));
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

    @Test
    void builderColumnsRejectsANullNameBeforeAConnectionIsObtained() {
        final DataTransferUtil.CsvExportBuilder builder = DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT id, name FROM users");

        assertThrows(IllegalArgumentException.class, () -> builder.columns(COLUMNS_WITH_NULL));

        verifyNoInteractions(mockDataSource);
    }

    @Test
    void builderColumnsRejectsANullNameBeforeTheConnectionIsUsed() {
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id, name FROM users").columns(COLUMNS_WITH_NULL).to(new StringWriter()));

        verifyNoInteractions(mockConnection);
    }

    @Test
    void builderColumnsAcceptsNullEmptyAndNonNullNames() {
        final DataTransferUtil.CsvExportBuilder builder = DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT id FROM users");

        builder.columns(null).columns(List.of()).columns(List.of("id"));

        verifyNoInteractions(mockDataSource);
    }

    @Test
    @SuppressWarnings("deprecation")
    void connectionExportRejectsANullColumnNameBeforeTheStatementIsPrepared(@TempDir final Path directory) throws Exception {
        final File output = directory.resolve("users.csv").toFile();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT id, name FROM users", COLUMNS_WITH_NULL, output));

        verify(mockConnection, never()).prepareStatement(anyString());
        verify(mockConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        assertFalse(output.exists());
    }

    @Test
    @SuppressWarnings("deprecation")
    void statementExportRejectsANullColumnNameBeforeTheStatementIsExecuted(@TempDir final Path directory) throws Exception {
        final File output = directory.resolve("users.csv").toFile();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockPreparedStatement, COLUMNS_WITH_NULL, output));

        verify(mockPreparedStatement, never()).executeQuery();
        assertFalse(output.exists());
    }

    @Test
    @SuppressWarnings("deprecation")
    void resultSetExportStillRejectsANullColumnNameBeforeWriting() {
        final StringWriter output = new StringWriter();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockResultSet, COLUMNS_WITH_NULL, output));

        assertEquals("", output.toString());
    }

    @Test
    void missingMetadataLeavesExistingCsvAndBorrowedCursorUntouched(@TempDir final Path directory) throws Exception {
        final Path output = Files.writeString(directory.resolve("users.csv"), "existing data");
        when(mockResultSet.getMetaData()).thenReturn(null);

        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockResultSet).to(output.toFile()));

        assertEquals("existing data", Files.readString(output));
        verify(mockResultSet, never()).next();
        verify(mockResultSet, never()).close();
    }

    @Test
    void csvExportBuilderColumnsReportsColumnsParamNameAndDeduplicatesAcrossCalls() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsvFrom(rs).columns(Arrays.asList("id", null)));
        assertTrue(error.getMessage().contains("'columns'"), error.getMessage());

        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(2);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("name");
        when(rs.next()).thenReturn(true, false, true, false);
        when(rs.getObject(1)).thenReturn(42);

        final DataTransferUtil.CsvExportBuilder builder = DataTransferUtil.exportCsvFrom(rs).columns(List.of("id", "id"));
        final StringWriter first = new StringWriter();
        final StringWriter second = new StringWriter();
        assertEquals(1, builder.to(first));
        assertEquals(1, builder.to(second));
        assertEquals("\"id\"\n42", first.toString());
        assertEquals("\"id\"\n42", second.toString());
    }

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

    @Test
    void exportingABorrowedProxyReleasesEachClobAndLeavesTheCursorOpen() throws SQLException {
        final Clob note = mock(Clob.class);
        when(note.length()).thenReturn(3L);
        when(note.getSubString(1, 3)).thenReturn("a,b");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("note");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(null, note);
        final ResultSet rs = ResultSetProxy.wrap(mockResultSet);
        final StringWriter csv = new StringWriter();

        assertEquals(2, DataTransferUtil.exportCsvFrom(rs).to(csv));
        assertEquals("\"note\"\nnull\n\"a,b\"", csv.toString());
        verify(note).free();
        verify(mockResultSet, never()).close();
    }

    private void stubSingleColumn(final Object first, final Object... others) throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("v");
        when(mockResultSet.next()).thenReturn(true, others.length > 0, false);
        when(mockResultSet.getObject(1)).thenReturn(first, others);
    }

    @Test
    void exportFreesEachArrayAndXmlHandleItReads() throws SQLException {
        final Array numbers = mock(Array.class);
        when(numbers.getArray()).thenReturn(new Integer[] { 1, 2 });
        final SQLXML xml = mock(SQLXML.class);
        when(xml.getString()).thenReturn("<a/>");
        stubSingleColumn(numbers, xml);
        final StringWriter csv = new StringWriter();

        assertEquals(2, DataTransferUtil.exportCsv(mockResultSet, csv));

        assertEquals("\"v\"\n\"[1, 2]\"\n\"<a/>\"", csv.toString());
        verify(numbers).free();
        verify(xml).free();
    }

    @Test
    void exportToleratesDriversThatCannotFreeAnArray() throws SQLException {
        final Array first = mock(Array.class);
        when(first.getArray()).thenReturn(new Integer[] { 1 });
        doThrow(new SQLFeatureNotSupportedException("free")).when(first).free();
        final Array second = mock(Array.class);
        when(second.getArray()).thenReturn(new Integer[] { 2 });
        doThrow(new AbstractMethodError("free")).when(second).free();
        stubSingleColumn(first, second);
        final StringWriter csv = new StringWriter();

        assertEquals(2, DataTransferUtil.exportCsv(mockResultSet, csv));
        assertEquals("\"v\"\n\"[1]\"\n\"[2]\"", csv.toString());
    }

    @Test
    void failureReadingAnArrayIsTheDriversSqlExceptionAndStillFreesTheHandle() throws SQLException {
        final SQLException readFailure = new SQLException("array read failed");
        final SQLException freeFailure = new SQLException("free failed");
        final Array array = mock(Array.class);
        when(array.getArray()).thenThrow(readFailure);
        doThrow(freeFailure).when(array).free();
        stubSingleColumn(array);

        final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockResultSet, new StringWriter()));

        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
    }

    @Test
    void failureFreeingAWrittenHandleIsReported() throws SQLException {
        final SQLException freeFailure = new SQLException("free failed");
        final SQLXML xml = mock(SQLXML.class);
        when(xml.getString()).thenReturn("<a/>");
        doThrow(freeFailure).when(xml).free();
        stubSingleColumn(xml);

        assertSame(freeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockResultSet, new StringWriter())));
    }

    @Test
    void exportingARowSetKeepsItsArraysReadable() throws SQLException {
        // A cached row set returns the array it stores, so it can be exported again.
        final Array stored = mock(Array.class);
        when(stored.getArray()).thenReturn(new Integer[] { 1 });
        final RowSet rows = mock(RowSet.class);
        when(rows.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("v");
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(stored);

        assertEquals(1, DataTransferUtil.exportCsv(rows, new StringWriter()));
        verify(stored, never()).free();
    }

    // ===== Export File Close Failure Precedence =====

    private static ResultSet resultSetForFileClose(final SQLException readFailure) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(metadata);

        if (readFailure == null) {
            when(rs.next()).thenReturn(false);
        } else {
            when(rs.next()).thenThrow(readFailure);
        }

        return rs;
    }

    @Test
    void fatalWriterCloseFailureTakesPrecedenceOverTheExportFailure(@TempDir final Path directory) throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final OutOfMemoryError closeFailure = new OutOfMemoryError("close failed");
        final ResultSet rs = resultSetForFileClose(readFailure);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> DataTransferUtil.exportCsv(rs, output));

            assertSame(closeFailure, thrown);
            assertArrayEquals(new Throwable[] { readFailure }, thrown.getSuppressed());
            assertEquals(1, writers.constructed().size());
            verify(writers.constructed().get(0)).close();
        }
    }

    @Test
    void ordinaryWriterCloseFailureIsSuppressedOnTheExportFailure(@TempDir final Path directory) throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final IOException closeFailure = new IOException("close failed");
        final ResultSet rs = resultSetForFileClose(readFailure);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(rs).to(output));

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
        }
    }

    @Test
    void writerCloseFailureAfterASuccessfulExportIsReported(@TempDir final Path directory) throws Exception {
        final IOException closeFailure = new IOException("close failed");
        final ResultSet rs = resultSetForFileClose(null);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(rs, output));

            assertSame(closeFailure, thrown.getCause());
        }
    }

    // ===== SQL Comments, Trailing Semicolons & Dialect Boundaries =====

    private record SqlCapture(Connection conn, List<String> preparedSql, SQLException stop) {
    }

    private static SqlCapture capturingConnection(final String product) throws SQLException {
        final List<String> preparedSql = new ArrayList<>();
        final SQLException stop = new SQLException("stop after prepare");
        final Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            preparedSql.add(invocation.getArgument(0));
            throw stop;
        });
        if (product != null) {
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(conn.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn(product);
        }
        return new SqlCapture(conn, preparedSql, stop);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT /*+ FULL(t) */ * FROM t", "SELECT /*!40001 SQL_NO_CACHE */ id FROM t",
            "SELECT /*+ MAX_EXECUTION_TIME(1000) */ id, name FROM t WHERE id > 0" })
    void connectionExportsPrepareTheCallersSqlWithItsComments(final String sql, @TempDir final Path directory) throws Exception {
        final SqlCapture capture = capturingConnection(null);

        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), sql, new StringWriter())));
        assertSame(capture.stop(),
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), sql, directory.resolve("a.csv").toFile())));
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(capture.conn(), sql).to(new StringWriter())));

        final File file = directory.resolve("b.csv").toFile();
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(capture.conn(), sql).to(file)));

        assertEquals(List.of(sql, sql, sql, sql), capture.preparedSql());
    }

    @Test
    void dataSourceExportPreparesTheCallersSqlWithItsComments() throws Exception {
        final SqlCapture capture = capturingConnection(null);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(capture.conn());
        final String sql = "SELECT /*+ INDEX(t t_idx) */ id FROM t";

        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(ds, sql, new StringWriter())));
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(ds, sql).to(new StringWriter())));

        assertEquals(List.of(sql, sql), capture.preparedSql());
    }

    private static void assertExportPreparesSql(final String sql, final String expected, final String product) throws Exception {
        final SqlCapture capture = capturingConnection(product);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(capture.conn());

        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), sql, new StringWriter())));
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(capture.conn(), sql).to(new StringWriter())));
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(ds, sql, new StringWriter())));

        assertEquals(List.of(expected, expected, expected), capture.preparedSql());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "SELECT id FROM t;|SELECT id FROM t", "SELECT id FROM t ; ; |SELECT id FROM t",
            "SELECT /*+ FULL(t) */ id FROM t;;|SELECT /*+ FULL(t) */ id FROM t", "SELECT id FROM t /* tail */;|SELECT id FROM t /* tail */",
            "SELECT ';' FROM t|SELECT ';' FROM t" })
    void trailingSemicolonsAreRemovedAndTheRestIsKept(final String sql, final String expected) throws Exception {
        assertExportPreparesSql(sql, expected, "H2");
    }

    static Stream<Arguments> terminatorsBeforeTrailingComments() {
        return Stream.of( //
                Arguments.of("H2", "SELECT id FROM t; -- tail", "SELECT id FROM t -- tail"), //
                Arguments.of("H2", "SELECT id FROM t; /* tail */", "SELECT id FROM t /* tail */"), //
                Arguments.of("H2", "SELECT id FROM t;\n-- tail\n", "SELECT id FROM t\n-- tail"), //
                Arguments.of("H2", "SELECT id FROM t;; -- a\n; /* b */ ;", "SELECT id FROM t -- a\n /* b */"), //
                Arguments.of("H2", "SELECT /*+ FULL(t) */ id FROM t; /*+ tail */", "SELECT /*+ FULL(t) */ id FROM t /*+ tail */"), //
                Arguments.of("H2", "SELECT id FROM t; -- a; b;", "SELECT id FROM t -- a; b;"), //
                Arguments.of("H2", "SELECT 1; /* cost $5 */", "SELECT 1 /* cost $5 */"), //
                Arguments.of("H2", "SELECT 1; -- $1", "SELECT 1 -- $1"), //
                Arguments.of("PostgreSQL", "SELECT $$a; -- $$; -- $3", "SELECT $$a; -- $$ -- $3"), //
                Arguments.of("PostgreSQL", "SELECT $q$a; /* $q$; /* cost $5 */", "SELECT $q$a; /* $q$ /* cost $5 */"), //
                Arguments.of("H2", "SELECT id FROM t; /* a; b */", "SELECT id FROM t /* a; b */"), //
                Arguments.of("MySQL", "SELECT id FROM t; # tail", "SELECT id FROM t # tail"), //
                Arguments.of("SQLite", "SELECT @item(a;--b); -- tail", "SELECT @item(a;--b) -- tail"), //
                Arguments.of("PostgreSQL", "SELECT cost$usd FROM prices; -- tail", "SELECT cost$usd FROM prices -- tail"), //
                Arguments.of("H2", "SELECT ';' FROM t; -- c", "SELECT ';' FROM t -- c"), //
                Arguments.of("H2", "SELECT \"a;\" FROM t; -- c", "SELECT \"a;\" FROM t -- c"), //
                Arguments.of("MySQL", "SELECT `a;` FROM t; /* c */", "SELECT `a;` FROM t /* c */"), //
                Arguments.of("Microsoft SQL Server", "SELECT [a;] FROM t; -- c", "SELECT [a;] FROM t -- c"), //
                Arguments.of("H2", "-- Keep comments\nSELECT id FROM t; /* tail */", "-- Keep comments\nSELECT id FROM t /* tail */"), //
                Arguments.of("Microsoft SQL Server", "SELECT id FROM #temp; -- c", "SELECT id FROM #temp -- c"), //
                // Only the last statement's terminator is removed.
                Arguments.of("H2", "SELECT 1 AS a; SELECT 2 AS b; -- c", "SELECT 1 AS a; SELECT 2 AS b -- c"), //
                Arguments.of("H2", "SELECT 1 AS a; -- c\nSELECT 2 AS b", "SELECT 1 AS a; -- c\nSELECT 2 AS b"));
    }

    @ParameterizedTest
    @MethodSource
    void terminatorsBeforeTrailingComments(final String product, final String sql, final String expected) throws Exception {
        assertExportPreparesSql(sql, expected, product);
    }

    /** A ';' or comment opener inside a literal, quoted identifier or comment is text, not a terminator. */
    static Stream<Arguments> semicolonsThatAreNotTerminatorsAreKept() {
        return Stream.of( //
                Arguments.of("H2", "SELECT 'x; -- y' FROM t"), //
                Arguments.of("H2", "SELECT 'x; /* y */' FROM t"), //
                Arguments.of("H2", "SELECT \"x; -- y\" FROM t"), //
                Arguments.of("MySQL", "SELECT `x; -- y` FROM t"), //
                Arguments.of("H2", "SELECT id FROM t -- a; b"), //
                Arguments.of("H2", "SELECT id FROM t /* a; b */"), //
                Arguments.of("H2", "SELECT 'it''s; -- x' FROM t"), //
                // MySQL: the backslash escapes the quote, so the whole tail is one literal.
                Arguments.of("MySQL", "SELECT 'a\\'; -- ' FROM t"), //
                // Oracle alternative quotes and PostgreSQL dollar quotes may contain comment delimiters.
                Arguments.of("Oracle", "SELECT q'[O'Reilly; -- more]' FROM dual"), //
                Arguments.of("PostgreSQL", "SELECT $$a; -- $$"), //
                Arguments.of("PostgreSQL", "SELECT $q$a; /* $q$"));
    }

    @ParameterizedTest
    @MethodSource
    void semicolonsThatAreNotTerminatorsAreKept(final String product, final String sql) throws Exception {
        assertExportPreparesSql(sql, sql, product);
    }

    @ParameterizedTest
    @ValueSource(strings = { "(ARRAY['a]; -- x'])[1] = 'a] -- x'", "LENGTH('C:\\') = 3 AND '; -- x' = ' -- x'" })
    void literalSemicolonsCannotChangeWhichRowsAreExported(final String predicate) throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:csv_literal_semicolons")) {
            for (final String suffix : List.of("", ";", "; -- tail")) {
                final String sql = "SELECT 'ok' AS result WHERE " + predicate + suffix;
                assertEquals(0, DataTransferUtil.exportCsv(conn, sql, new StringWriter()), sql);
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "MySQL|SELECT 'a\\'; -- ' FROM t; #tail|SELECT 'a\\'; -- ' FROM t #tail",
            "PostgreSQL|SELECT E'a\\'; -- ' FROM t;|SELECT E'a\\'; -- ' FROM t", "Microsoft SQL Server|SELECT [x; -- y] FROM t;|SELECT [x; -- y] FROM t",
            "H2|SELECT 'C:\\' AS path, '; -- tail' AS msg; //tail|SELECT 'C:\\' AS path, '; -- tail' AS msg //tail",
            "H2 Database|SELECT 1; //tail|SELECT 1 //tail" })
    void terminatorsRespectTheDatabaseSyntax(final String product, final String sql, final String expected) throws SQLException {
        final SqlCapture capture = capturingConnection(product);
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), sql, new StringWriter())));
        assertEquals(List.of(expected), capture.preparedSql());
    }

    @Test
    void postgresBacktickOperatorDoesNotCorruptTrailingSemicolonStripping() throws SQLException {
        final SqlCapture capture = capturingConnection("PostgreSQL");

        final String queryWithTrailing = "SELECT a ` b FROM t;";
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), queryWithTrailing, new StringWriter())));

        final String queryWithLiteralSemicolon = "SELECT a ` b FROM t WHERE z = 'p`q' AND w = '; -- x'";
        assertSame(capture.stop(),
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), queryWithLiteralSemicolon, new StringWriter())));

        assertEquals(List.of("SELECT a ` b FROM t", queryWithLiteralSemicolon), capture.preparedSql());
    }

    @Test
    void hsqlDbUnicodeWhitespaceAfterTheTerminatorIsRemoved() throws SQLException {
        final SqlCapture capture = capturingConnection("HSQLDB");
        assertSame(capture.stop(),
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), "SELECT 1 FROM (VALUES(0));\u00A0", new StringWriter())));
        assertEquals(List.of("SELECT 1 FROM (VALUES(0))"), capture.preparedSql());
    }

    @Test
    void unicodeSpacesInSqliteIdentifiersAreNotTrimmed() throws SQLException {
        final SqlCapture capture = capturingConnection("SQLite");
        final String withTerminator = "SELECT 1 AS foo\u3000;";
        final String withoutTerminator = "SELECT 1 AS foo\u3000";
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), withTerminator, new StringWriter())));
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), withoutTerminator, new StringWriter())));
        assertEquals(List.of("SELECT 1 AS foo\u3000", "SELECT 1 AS foo\u3000"), capture.preparedSql());
    }

    @Test
    void metadataFailuresAndBlankProductNamesFollowTheDocumentedContract() throws SQLException {
        final Connection noMetadata = mock(Connection.class);
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(noMetadata, "SELECT 1;", new StringWriter()));

        final Connection metadataFailure = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadataFailure.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenThrow(new SQLException("metadata"));
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(metadataFailure, "SELECT 1;", new StringWriter()));

        final Connection blankName = mock(Connection.class);
        final DatabaseMetaData blankMetadata = mock(DatabaseMetaData.class);
        when(blankName.getMetaData()).thenReturn(blankMetadata);
        when(blankMetadata.getDatabaseProductName()).thenReturn(" ");
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(blankName, "SELECT 1;", new StringWriter()));
    }

    @Test
    void theMetadataVersionIsNotNeededToStripATerminator() throws SQLException {
        final SqlCapture capture = capturingConnection("Oracle");
        final DatabaseMetaData metadata = capture.conn().getMetaData();
        assertSame(capture.stop(),
                assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), "SELECT 'C:\\' FROM dual;", new StringWriter())));
        verify(metadata, never()).getDatabaseProductVersion();
        assertEquals(List.of("SELECT 'C:\\' FROM dual"), capture.preparedSql());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "PostgreSQL|SELECT $tag$unfinished; -- keep this;",
            "Oracle|SELECT nq'<unfinished; -- keep this;", "Oracle|SELECT 1 FROM dual; /* unfinished;", "SQLite|SELECT [unfinished;",
            "MySQL|SELECT 'unfinished;" })
    void incompleteSqlTokensLeaveTerminatorsForTheDriver(final String database, final String sql) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(database);
        final SQLException failure = new SQLException("invalid SQL");
        when(mockPreparedStatement.executeQuery()).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockConnection, sql, new StringWriter())));
        verify(mockConnection).prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "Snowflake|SELECT $$a; // b$$| // keep", "CockroachDB|SELECT $tag$x; -- text$tag$| -- keep",
            "DB2|SELECT 'x;' FROM SYSIBM.SYSDUMMY1| -- keep", "SAP ASE|SELECT [a;]]b] FROM items| -- keep" })
    void exportPreservesDialectSpecificTextAroundTheTerminator(final String database, final String expression, final String comment) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(database);
        final String whitespace = "\t\f\u000B\r\n";
        final String sql = expression + ";" + whitespace + comment;

        assertEquals(0, DataTransferUtil.exportCsvFrom(mockConnection, sql).to(new StringWriter()));
        verify(mockConnection).prepareStatement(expression + whitespace + comment, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
    }

    @Test
    void exportStripsSemicolonOnlySqlToEmptyBeforePreparingStatement() throws SQLException {
        final SqlCapture capture = capturingConnection("H2");
        assertSame(capture.stop(), assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(capture.conn(), " ; ", new StringWriter())));
        assertEquals(List.of(""), capture.preparedSql());
    }

    @Test
    void exportCsv_recycleFailureAfterNonIoPrimaryFailureIsSuppressed() throws Exception {
        final SQLException primary = new SQLException("cursor failed");
        final IOException recycleIo = new IOException("flush during recycle failed");
        final Writer failingOnFlush = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) throws IOException {
                throw recycleIo;
            }

            @Override
            public void flush() throws IOException {
                throw recycleIo;
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col");
        when(mockResultSet.next()).thenThrow(primary);

        final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(mockResultSet, failingOnFlush));
        assertSame(primary, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        final UncheckedIOException suppressed = assertInstanceOf(UncheckedIOException.class, thrown.getSuppressed()[0]);
        assertSame(recycleIo, suppressed.getCause());
    }

    @Test
    void exportCsv_nonIoRecycleFailureAfterIoPrimaryFailureIsSuppressed() throws Exception {
        final IOException primaryIo = new IOException("read failed");
        final IllegalStateException recycleRuntime = new IllegalStateException("write during recycle failed");
        final Writer writer = new Writer() {
            @Override
            public void write(final char[] cbuf, final int off, final int len) {
                throw recycleRuntime;
            }

            @Override
            public void flush() {
                throw recycleRuntime;
            }

            @Override
            public void close() {
            }
        };

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenThrow(new com.landawn.abacus.exception.UncheckedIOException(primaryIo));

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(mockResultSet, writer));
        assertSame(primaryIo, thrown.getCause());
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(recycleRuntime, thrown.getSuppressed()[0]);
    }
}
