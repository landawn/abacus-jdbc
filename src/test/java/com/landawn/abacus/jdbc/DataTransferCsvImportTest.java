package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.util.CsvUtil;
import com.landawn.abacus.util.Throwables;

class DataTransferCsvImportTest extends DataTransferUtilTestSupport {

    @Test
    void customCsvParsersReceivePhysicalLinesAndAHeaderWithoutTheBom() throws SQLException {
        final Function<String, String[]> previousHeader = CsvUtil.getCurrentHeaderParser();
        final BiConsumer<String, String[]> previousLine = CsvUtil.getCurrentLineParser();
        final List<String> records = new ArrayList<>();

        try {
            CsvUtil.setHeaderParser(line -> {
                records.add(line);
                return new String[] { "title" };
            });
            CsvUtil.setLineParser((line, row) -> row[0] = line);
            // EOF must bypass both parsers, even with the custom-header adapter.
            assertEquals(0, DataTransferUtil.importCsv(new StringReader(""), mockPreparedStatement, (query, row) -> records.add(row[0])));
            assertTrue(records.isEmpty());
            verifyNoInteractions(mockPreparedStatement);
            final String csv = "\uFEFF\"title\r\n\"first\nsecond\"";
            assertEquals(2, DataTransferUtil.importCsv(new StringReader(csv), mockPreparedStatement, (query, row) -> records.add(row[0])));
            assertEquals(List.of("\"title", "\"first", "second\""), records);
        } finally {
            if (previousHeader == CsvUtil.CSV_HEADER_PARSER) {
                CsvUtil.resetHeaderParser();
            } else {
                CsvUtil.setHeaderParser(previousHeader);
            }
            if (previousLine == CsvUtil.CSV_LINE_PARSER) {
                CsvUtil.resetLineParser();
            } else {
                CsvUtil.setLineParser(previousLine);
            }
        }
    }

    @Test
    void extraFieldsDoNotEchoAnUnboundedRecordInTheError() throws SQLException {
        final String record = "a".repeat(20_000) + ",unexpected";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsv(new StringReader("id\n" + record), mockPreparedStatement, (query, row) -> {
                    throw new AssertionError("An invalid row must not be bound");
                }));

        assertEquals("CSV data row has more fields than the header's 1 column(s): " + record.substring(0, 256) + "...", failure.getMessage());
        verify(mockPreparedStatement, never()).addBatch();
    }

    @Test
    void csvBuilderBindsAndBatchesOnlyAcceptedRows() throws SQLException {
        final StringReader csv = new StringReader("id,state\n1,keep\n2,skip\n3,keep");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        final long count = DataTransferUtil.importCsvFrom(csv)
                .filter(row -> "keep".equals(row[1]))
                .parameterSetter((query, row) -> query.setString(1, row[0]))
                .batchSize(2)
                .to(mockPreparedStatement);

        assertEquals(2, count);
        verify(mockPreparedStatement).setString(1, "1");
        verify(mockPreparedStatement, never()).setString(1, "2");
        verify(mockPreparedStatement).setString(1, "3");
        verify(mockPreparedStatement, times(2)).addBatch();
        verify(mockPreparedStatement).executeBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    void escapedQuotesRemainInsideAMultilineCsvField() throws SQLException {
        final List<String[]> rows = new ArrayList<>();
        final long count = DataTransferUtil.importCsv(new StringReader("id,note\n1,\"a\"\"b\nc\""), row -> true, mockPreparedStatement, 10, 0,
                (query, row) -> rows.add(row.clone()));

        assertEquals(1, count);
        assertEquals(List.of("1", "a\"b\nc"), Arrays.asList(rows.get(0)));
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 20, 400 })
    void unterminatedCsvFieldsFailWithBoundedDiagnosticText(final int length) throws SQLException {
        final String record = "1,\"" + "x".repeat(length);
        final ParsingException failure = assertThrows(ParsingException.class,
                () -> DataTransferUtil.importCsv(new StringReader("id,note\n" + record), row -> true, mockPreparedStatement, 10, 0, (query, row) -> {
                    throw new AssertionError("An incomplete row must not be bound");
                }));

        assertEquals("Un-terminated quoted field at end of CSV input: " + (record.length() > 256 ? record.substring(0, 256) + "..." : record),
                failure.getMessage());
        verify(mockPreparedStatement, never()).addBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    public void testImportCSVWithSkippedRows() throws SQLException, IOException, Exception {
        // Setup
        Reader reader = new StringReader("col1,col2\nval1,val2\nval3,val4");
        Predicate<String[]> filter = row -> row[0].equals("val1");
        Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> {
            stmt.setString(1, row[0]);
            stmt.setString(2, row[1]);
        };

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importCsv(reader, filter, mockPreparedStatement, 1, 0, stmtSetter);

        // Verify
        assertEquals(1, result); // Only 1 row matches filter
        verify(mockPreparedStatement, times(1)).addBatch();
    }

    // importCsv with batchSize=1 and a positive interval exercises the pause between batch executions
    // (DataTransferUtil L1918).
    @Test
    public void testImportCsv_BatchInterval() throws Exception {
        final Reader reader = new StringReader("col1\nv1\nv2");
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, row[0]);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final long result = DataTransferUtil.importCsv(reader, row -> true, mockPreparedStatement, 1, 1L, stmtSetter);

        assertEquals(2, result);
        verify(mockPreparedStatement, times(2)).addBatch();
    }

    // BUG FIX: importCsv read one physical line per row, so a quoted field containing a line break (which exportCsv
    // writes for such a value) was split and failed with ParsingException. With the default parsers it must be read
    // as one logical record, keeping LF and CRLF exactly, like CsvUtil's own loaders.
    @Test
    public void testImportCsv_QuotedFieldWithLineBreakIsOneRecord() throws SQLException {
        final List<String[]> rows = new ArrayList<>();

        final long result = DataTransferUtil.importCsv(new StringReader("id,note\r\n1,\"line1\nline2\"\r\n2,\"a\r\nb\"\n3,plain"), row -> true,
                mockPreparedStatement, 10, 0, (query, row) -> rows.add(row.clone()));

        assertEquals(3, result);
        assertEquals(3, rows.size());
        assertEquals(List.of("1", "line1\nline2"), Arrays.asList(rows.get(0)));
        assertEquals(List.of("2", "a\r\nb"), Arrays.asList(rows.get(1)));
        assertEquals(List.of("3", "plain"), Arrays.asList(rows.get(2)));
        verify(mockPreparedStatement, times(3)).addBatch();
    }

    // BUG FIX: a UTF-8 byte-order mark before a quoted first header field hid its opening quote, so the header
    // "a,b",c was split into three columns and every row array was one slot too wide. The mark is stripped from the
    // header like CsvUtil's own loaders do.
    @Test
    public void testImportCsv_ByteOrderMarkDoesNotHideQuotedHeaderField() throws SQLException {
        final List<String[]> rows = new ArrayList<>();

        final long result = DataTransferUtil.importCsv(new StringReader("\uFEFF\"a,b\",c\n1,2"), row -> true, mockPreparedStatement, 10, 0,
                (query, row) -> rows.add(row.clone()));

        assertEquals(1, result);
        assertEquals(List.of("1", "2"), Arrays.asList(rows.get(0)));
    }

    /**
     * Regression test for stale-data leakage in
     * {@code importCsv(Reader, Predicate, PreparedStatement, int, long, BiConsumer)}.
     *
     * <p>Before the fix the {@code output} array was nulled only when a row passed the
     * filter. When the filter rejected a row that had values in every column and the
     * next row had fewer columns, the trailing positions of the output array still held
     * the rejected row's values, so they leaked into the accepted row's parameters.
     * The fix nulls the array on the rejection path too.</p>
     */
    @Test
    public void testImportCsv_FilterRejection_DoesNotLeakStaleColumnValues() throws SQLException, IOException, Exception {
        // Header has 3 columns; rejected row fills all 3; accepted row has only 2 trailing nulls if parser leaves them
        final String csv = "c1,c2,c3\nreject,REJ_B,REJ_C\nkeep,K_B,K_C";

        final Reader reader = new StringReader(csv);
        final Predicate<String[]> filter = row -> "keep".equals(row[0]);

        final java.util.concurrent.atomic.AtomicReference<String[]> capturedRow = new java.util.concurrent.atomic.AtomicReference<>();
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (pq, row) -> {
            capturedRow.set(row.clone());
            pq.setString(1, row[0]);
            pq.setString(2, row[1]);
            pq.setString(3, row[2]);
        };

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final long result = DataTransferUtil.importCsv(reader, filter, mockPreparedStatement, 10, 0L, stmtSetter);

        assertEquals(1, result);
        // Accepted row's captured values must be exactly the keep row's values - no leakage from the rejected row.
        final String[] captured = capturedRow.get();
        assertEquals("keep", captured[0]);
        assertEquals("K_B", captured[1]);
        assertEquals("K_C", captured[2]);
    }

    @Test
    void readFailureAfterACompleteRow_clearsThePendingBatchAndPreservesTheCleanupFailure() throws SQLException {
        final IOException readFailure = new IOException("disconnected input");
        final SQLException cleanupFailure = new SQLException("clear batch");
        final Reader input = new Reader() {
            private final StringReader prefix = new StringReader("name\nfirst\n\"unfinished");

            @Override
            public int read(final char[] buffer, final int offset, final int length) throws IOException {
                final int count = prefix.read(buffer, offset, length);
                if (count < 0) {
                    throw readFailure;
                }
                return count;
            }

            @Override
            public void close() {
                throw new AssertionError("The caller owns the reader");
            }
        };
        doThrow(cleanupFailure).when(mockPreparedStatement).clearBatch();

        final java.io.UncheckedIOException thrown = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.importCsv(input, row -> true, mockPreparedStatement, 3, 0, (query, row) -> query.setString(1, row[0])));

        assertSame(readFailure, thrown.getCause());
        assertEquals(List.of(cleanupFailure), List.of(thrown.getSuppressed()));
        verify(mockPreparedStatement).setString(1, "first");
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement, never()).executeBatch();
        verify(mockPreparedStatement, never()).close();
    }

    // importCsv with an empty reader returns 0 without touching the statement (DataTransferUtil L1892-1893).
    @Test
    public void testImportCsv_EmptyReader_ReturnsZero() throws Exception {
        final Reader reader = new StringReader("");
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, row[0]);

        final long result = DataTransferUtil.importCsv(reader, row -> true, mockPreparedStatement, 1, 0L, stmtSetter);

        assertEquals(0, result);
        verify(mockPreparedStatement, never()).addBatch();
    }

    /**
     * Contract test for CSV short-row padding in
     * {@code importCsv(Reader, Predicate, PreparedStatement, int, long, BiConsumer)}.
     *
     * <p>The header determines the reusable row-array width. A data row with FEWER fields than the
     * header must be accepted and its missing trailing positions padded with {@code null} (class doc,
     * "CSV row width"; {@code parseCsvRow} only rejects rows WIDER than the header). This pins the
     * padding contract: the row array handed to the parameter setter is header-width with {@code null}
     * in every position the short row did not supply, and those {@code null}s are what get bound to
     * the statement parameters.</p>
     */
    @Test
    @Tag("2025")
    public void testImportCsv_RowShorterThanHeader_PadsMissingTrailingColumnsWithNull() throws Exception {
        // Header has 3 columns; the single accepted data row supplies only the first field.
        final String csv = "c1,c2,c3\nonly1";
        final Reader reader = new StringReader(csv);

        final java.util.concurrent.atomic.AtomicReference<String[]> capturedRow = new java.util.concurrent.atomic.AtomicReference<>();
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (pq, row) -> {
            capturedRow.set(row.clone());
            pq.setString(1, row[0]);
            pq.setString(2, row[1]);
            pq.setString(3, row[2]);
        };

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final long result = DataTransferUtil.importCsv(reader, row -> true, mockPreparedStatement, 10, 0L, stmtSetter);

        assertEquals(1, result);
        // The setter received a header-width row: field 0 from the CSV, trailing positions padded with null.
        final String[] captured = capturedRow.get();
        assertEquals(3, captured.length);
        assertEquals("only1", captured[0]);
        assertNull(captured[1]);
        assertNull(captured[2]);
        // And the padded nulls are exactly what was bound to the trailing statement parameters.
        verify(mockPreparedStatement).setString(1, "only1");
        verify(mockPreparedStatement).setString(2, null);
        verify(mockPreparedStatement).setString(3, null);
    }

    // The class documentation ("CSV records") states that an empty line is a data row, not skipped, and that the
    // terminator ending the last record adds no row.
    @Test
    void importCsv_emptyLines_areRowsButTheFinalLineTerminatorIsNot() throws SQLException {
        final List<List<String>> rows = new ArrayList<>();

        final long count = DataTransferUtil.importCsv(new StringReader("a,b\n\n1,2\r\n\r\n"), mockPreparedStatement,
                (query, row) -> rows.add(Arrays.asList(row.clone())));

        assertEquals(3, count);
        assertEquals(List.of(Arrays.asList("", null), List.of("1", "2"), Arrays.asList("", null)), rows);
        verify(mockPreparedStatement, times(3)).addBatch();

        // As the first line, the empty line is the header, of one column.
        rows.clear();
        assertEquals(1, DataTransferUtil.importCsv(new StringReader("\n7\n"), mockPreparedStatement, (query, row) -> rows.add(Arrays.asList(row.clone()))));
        assertEquals(List.of(List.of("7")), rows);
    }

    @Test
    public void testImportCsv_RowWiderThanHeaderHasDescriptiveFailure() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsv(new StringReader("c1,c2\n1,2,3"), row -> true, mockPreparedStatement, 10, 0, (query, row) -> {
                    // Parsing must fail before the setter is invoked.
                }));

        assertTrue(failure.getMessage().contains("more fields than the header's 2 column(s)"));
        verify(mockPreparedStatement, never()).addBatch();
    }

    // Tests for importCsv methods

    @Test
    public void testImportCSVFromFileWithDataSource() throws SQLException, IOException {
        // Setup
        File tempFile = File.createTempFile("test", ".csv");
        tempFile.deleteOnExit();
        java.nio.file.Files.write(tempFile.toPath(), Arrays.asList("col1,col2", "val1,val2"));

        Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> {
            stmt.setString(1, row[0]);
            stmt.setString(2, row[1]);
        };
        String insertSql = "INSERT INTO test_table (col1, col2) VALUES (?, ?)";

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importCsv(tempFile, mockDataSource, insertSql, stmtSetter);

        // Verify
        assertEquals(1, result); // 1 data row (header skipped)
        verify(mockDataSource).getConnection();
    }

    @Test
    public void testImportCSVFromFileWithFilter() throws SQLException, IOException, Exception {
        // Setup
        File tempFile = File.createTempFile("test", ".csv");
        tempFile.deleteOnExit();
        java.nio.file.Files.write(tempFile.toPath(), Arrays.asList("col1,col2", "valid,val2", "invalid,val3", "valid,val4"));

        Predicate<String[]> filter = row -> "valid".equals(row[0]);
        Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> {
            stmt.setString(1, row[0]);
            stmt.setString(2, row[1]);
        };
        String insertSql = "INSERT INTO test_table (col1, col2) VALUES (?, ?)";

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importCsv(tempFile, filter, mockPreparedStatement, 1, 0, stmtSetter);

        // Verify
        assertEquals(2, result); // 2 valid rows
        verify(mockPreparedStatement, times(2)).addBatch();
    }

    @Test
    public void testImportCSVFromReaderWithDataSource() throws SQLException, IOException {
        // Setup
        Reader reader = new StringReader("col1,col2\nval1,val2\nval3,val4");
        Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> {
            stmt.setString(1, row[0]);
            stmt.setString(2, row[1]);
        };
        String insertSql = "INSERT INTO test_table (col1, col2) VALUES (?, ?)";

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importCsv(reader, mockDataSource, insertSql, stmtSetter);

        // Verify
        assertEquals(2, result); // 2 data rows
        verify(mockDataSource).getConnection();
    }

    // A directory passed as the CSV file is an illegal argument, so it is rejected before the positional overloads acquire a
    // connection or prepare a statement.
    @SuppressWarnings("deprecation")
    @Test
    public void testImportCsvFromDirectory_RejectedBeforeConnectionAcquiredOrStatementPrepared() throws IOException {
        final File probe = File.createTempFile("dir_probe", ".csv");
        final File directory = probe.getAbsoluteFile().getParentFile();
        assertTrue(probe.delete());
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, row[0]);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(directory, dataSource, "INSERT INTO t VALUES (?)", stmtSetter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(directory, connection, "INSERT INTO t VALUES (?)", 10, 0, stmtSetter));

        verifyNoInteractions(dataSource, connection);
    }

    @Test
    public void testImportCsvFromDirectoryBuilder_RejectedBeforeConnectionAcquiredOrStatementPrepared() throws IOException {
        final File probe = File.createTempFile("dir_probe", ".csv");
        final File directory = probe.getAbsoluteFile().getParentFile();
        assertTrue(probe.delete());
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, row[0]);

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(stmtSetter).to(dataSource, "INSERT INTO t VALUES (?)"));
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(stmtSetter).to(connection, "INSERT INTO t VALUES (?)"));

        verifyNoInteractions(dataSource, connection);
    }

    // A CSV file that cannot be opened is reported with the java.io.UncheckedIOException the importCsv methods declare (IOUtil's
    // own UncheckedIOException is not a java.io.UncheckedIOException), for both the positional overload and the builder, and
    // the caller's statement is left untouched. A directory is still rejected as an illegal argument.
    @Test
    public void testImportCsvFromMissingFile_ThrowsDeclaredUncheckedIOExceptionWithoutTouchingStatement() throws IOException {
        final File missing = File.createTempFile("missing", ".csv");
        assertTrue(missing.delete());
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, row[0]);

        final java.io.UncheckedIOException positional = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.importCsv(missing, mockPreparedStatement, stmtSetter));
        assertTrue(positional.getCause() instanceof java.io.FileNotFoundException, String.valueOf(positional.getCause()));

        final java.io.UncheckedIOException builder = assertThrows(java.io.UncheckedIOException.class,
                () -> DataTransferUtil.importCsvFrom(missing).parameterSetter(stmtSetter).to(mockPreparedStatement));
        assertTrue(builder.getCause() instanceof java.io.FileNotFoundException, String.valueOf(builder.getCause()));

        final File directory = missing.getParentFile();
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(directory, mockPreparedStatement, stmtSetter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(stmtSetter).to(mockPreparedStatement));

        verifyNoInteractions(mockPreparedStatement);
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

        assertThrows(UncheckedIOException.class, () -> DataTransferUtil.importCsv(missing, ds, "INSERT INTO t VALUES (?)", setter));
        assertThrows(UncheckedIOException.class, () -> DataTransferUtil.importCsv(missing, conn, "INSERT INTO t VALUES (?)", 10, 0L, setter));
        assertThrows(UncheckedIOException.class, () -> DataTransferUtil.importCsvFrom(missing).parameterSetter(setter).to(ds, "INSERT INTO t VALUES (?)"));
        assertThrows(UncheckedIOException.class, () -> DataTransferUtil.importCsvFrom(missing).parameterSetter(setter).to(conn, "INSERT INTO t VALUES (?)"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(directory, row -> true, stmt, 10, 0L, setter));

        verifyNoInteractions(ds, conn, stmt);
    }

    // ===== Reader Ownership, Framing & Pending-Batch Cleanup =====

    private static final class CloseTrackingReader extends StringReader {
        boolean closed;

        CloseTrackingReader(final String s) {
            super(s);
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }

    private static Throwables.BiConsumer<PreparedQuery, String[], SQLException> capturingSetter(final List<String[]> sink) {
        return (q, row) -> sink.add(row.clone());
    }

    @Test
    public void testImportCsv_CallerSuppliedReaderIsNotClosed() throws SQLException {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 2 });
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (query, row) -> query.setString(1, row[0]);

        final CloseTrackingReader plain = new CloseTrackingReader("id\n1\n2");
        assertEquals(2, DataTransferUtil.importCsv(plain, mockPreparedStatement, setter));
        assertFalse(plain.closed);

        final CloseTrackingReader wrapped = new CloseTrackingReader("id\n1\n2");
        assertEquals(2, DataTransferUtil.importCsvFrom(new BufferedReader(wrapped)).parameterSetter(setter).to(mockPreparedStatement));
        assertFalse(wrapped.closed);

        final CloseTrackingReader viaBuilder = new CloseTrackingReader("id\n1\n2");
        assertEquals(2, DataTransferUtil.importCsvFrom(viaBuilder).parameterSetter(setter).to(mockPreparedStatement));
        assertFalse(viaBuilder.closed);

        verify(mockPreparedStatement, times(6)).addBatch();
        verify(mockPreparedStatement, times(3)).setString(1, "1");
        verify(mockPreparedStatement, times(3)).setString(1, "2");
    }

    @Test
    public void importCsvLeavesCallerSuppliedReaderOpen() throws Exception {
        final CloseTrackingReader reader = new CloseTrackingReader("id,name\n1,Alice\n2,Bob\n");
        final List<String[]> rows = new ArrayList<>();

        final long imported = DataTransferUtil.importCsv(reader, mockPreparedStatement, capturingSetter(rows));

        assertEquals(2, imported);
        assertEquals(List.of("1", "Alice"), List.of(rows.get(0)));
        assertEquals(List.of("2", "Bob"), List.of(rows.get(1)));
        assertFalse(reader.closed, "caller-supplied reader must not be closed by importCsv");
    }

    @Test
    public void importCsvLeavesCallerSuppliedBufferedReaderOpen() throws Exception {
        final CloseTrackingReader raw = new CloseTrackingReader("id\n9\n");
        final BufferedReader reader = new BufferedReader(raw);
        final List<String[]> rows = new ArrayList<>();

        final long imported = DataTransferUtil.importCsv(reader, mockPreparedStatement, capturingSetter(rows));

        assertEquals(1, imported);
        assertEquals("9", rows.get(0)[0]);
        assertFalse(raw.closed, "caller-supplied buffered reader must not be closed or detached by importCsv");
    }

    @Test
    public void importCsvRejectsRowWiderThanHeader() {
        final StringReader reader = new StringReader("id,name\n1,Alice,extra\n");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsv(reader, mockPreparedStatement, capturingSetter(new ArrayList<>())));
        assertTrue(failure.getMessage().contains("more fields than the header"), failure.getMessage());
    }

    @Test
    public void importCsvClearsPendingBatchWhenSetterFails() throws Exception {
        final StringReader reader = new StringReader("id\n1\n2\n3\n");
        final AtomicInteger calls = new AtomicInteger();
        final IllegalStateException boom = new IllegalStateException("setter failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> DataTransferUtil.importCsv(reader, mockPreparedStatement, (q, row) -> {
                    if (calls.incrementAndGet() == 2) {
                        throw boom;
                    }
                }));

        assertSame(boom, thrown);
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement).clearBatch();
        verify(mockPreparedStatement, never()).executeBatch();
    }

    @Test
    public void importCsvSuppressesClearBatchFailureOnOriginalFailure() throws Exception {
        final StringReader reader = new StringReader("id\n1\n2\n");
        final IllegalStateException boom = new IllegalStateException("setter failed");
        final SQLException cleanupFailure = new SQLException("clearBatch failed");
        doThrow(cleanupFailure).when(mockPreparedStatement).clearBatch();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> DataTransferUtil.importCsv(reader, mockPreparedStatement, (q, row) -> {
                    if ("2".equals(row[0])) {
                        throw boom;
                    }
                }));

        assertSame(boom, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(cleanupFailure, thrown.getSuppressed()[0]);
    }

    @Test
    public void importCsvKeepsQuotedLineBreaksInsideOneRecord() throws Exception {
        final List<String[]> rows = new ArrayList<>();

        final long imported = DataTransferUtil.importCsv(new StringReader("id,note\n1,\"a\nb\"\n2,\"c\r\nd\"\n"), mockPreparedStatement, capturingSetter(rows));

        assertEquals(2, imported);
        assertEquals("a\nb", rows.get(0)[1]);
        assertEquals("c\r\nd", rows.get(1)[1]);
    }

    @Test
    public void importCsvParsesVaryingWidthRecordsCorrectlyWithReusedBuffer() throws Exception {
        final StringBuilder csv = new StringBuilder("id,name\n");
        final List<String[]> expected = new ArrayList<>();
        final String longValue = "x".repeat(4096);

        for (int i = 0; i < 200; i++) {
            final String value = i % 3 == 0 ? longValue + i : "v" + i;
            csv.append(i).append(',').append(value).append('\n');
            expected.add(new String[] { String.valueOf(i), value });
        }

        final List<String[]> rows = new ArrayList<>();
        final long imported = DataTransferUtil.importCsv(new StringReader(csv.toString()), mockPreparedStatement, capturingSetter(rows));

        assertEquals(expected.size(), imported);

        for (int i = 0; i < expected.size(); i++) {
            assertEquals(List.of(expected.get(i)), List.of(rows.get(i)), "row " + i);
        }
    }

    @Test
    void importCsvReadsInBlocksAndResumesAfterAnOversizedMultilineRecord() throws Exception {
        final String longRecord = "x".repeat(100_000);
        final String csv = "\uFEFF\"a,\r\nb\",c\r\n1,\"" + longRecord + "\"\"x\r\ny\"\r\n2,end";
        final List<String[]> rows = new ArrayList<>();
        final BufferedReader reader = new BufferedReader(new StringReader(csv)) {
            @Override
            public int read() {
                throw new AssertionError("CSV input must be read in blocks");
            }

            @Override
            public int read(final char[] buffer, final int offset, final int length) throws IOException {
                return super.read(buffer, offset, Math.min(length, 7));
            }
        };

        assertEquals(2, DataTransferUtil.importCsv(reader, mockPreparedStatement, capturingSetter(rows)));
        assertEquals(List.of("1", longRecord + "\"x\r\ny"), List.of(rows.get(0)));
        assertEquals(List.of("2", "end"), List.of(rows.get(1)));
        assertEquals(-1, reader.read(new char[1], 0, 1), "The caller still owns the exhausted reader");
    }

    // ===== In-Place CSV Row Parsing & Buffer Lifecycle =====

    @SuppressWarnings("deprecation")
    private List<List<String>> importRows(final String csv) throws SQLException {
        final List<List<String>> rows = new ArrayList<>();
        final long count = DataTransferUtil.importCsv(new StringReader(csv), row -> true, mockPreparedStatement, 100, 0,
                (query, row) -> rows.add(new ArrayList<>(Arrays.asList(row))));
        assertEquals(count, rows.size());
        return rows;
    }

    @Test
    void defaultParserSplitsEachRecordLikeItsLineText() throws SQLException {
        final List<String> records = List.of("1, two ,3", "\"a,b\",\"say \"\"hi\"\"\",\" kept \"", " \"q\" ,\"x\"tail,mid\"dle", "", ",,", "only",
                "\"line\nbreak\",,z", "x".repeat(20_000) + ",\"" + "y".repeat(20_000) + "\",end");
        final List<List<String>> expected = new ArrayList<>();
        for (final String record : records) {
            final String[] row = new String[3];
            CsvUtil.CSV_LINE_PARSER.accept(record, row);
            expected.add(Arrays.asList(row));
        }

        // Includes short rows after full ones: their missing trailing fields must be null, not left from the previous row.
        assertEquals(expected, importRows("a,b,c\r\n" + String.join("\r\n", records) + "\r\n"));
        assertEquals(Arrays.asList("only", null, null), expected.get(5));
    }

    @Test
    void extraFieldsFailAsIllegalArgumentWithTheRecordTextForDefaultAndCustomParsers() throws SQLException {
        final BiConsumer<String, String[]> previous = CsvUtil.getCurrentLineParser();
        assertSame(CsvUtil.CSV_LINE_PARSER, previous);

        assertExtraFieldFailure();
        try {
            CsvUtil.setLineParser((line, row) -> CsvUtil.CSV_LINE_PARSER.accept(line, row));
            assertExtraFieldFailure();
        } finally {
            CsvUtil.resetLineParser();
        }
        verify(mockPreparedStatement, never()).executeBatch();
    }

    /** A custom parser that only writes the fields it finds must not expose values of the previous (also a rejected) row. */
    @Test
    void aRowNeverShowsValuesOfThePreviousRowForDefaultAndCustomParsers() throws SQLException {
        assertRowsAreCleared();
        try {
            CsvUtil.setLineParser((line, row) -> {
                final String[] fields = line.split(",");
                System.arraycopy(fields, 0, row, 0, fields.length);
            });
            assertRowsAreCleared();
        } finally {
            CsvUtil.resetLineParser();
        }
    }

    @SuppressWarnings("deprecation")
    private void assertRowsAreCleared() throws SQLException {
        final List<List<String>> rows = new ArrayList<>();
        final long count = DataTransferUtil.importCsv(new StringReader("a,b,c\n1,2,3\n4\nskip,x,y\n5,6"), row -> !"skip".equals(row[0]), mockPreparedStatement,
                100, 0, (query, row) -> {
                    rows.add(new ArrayList<>(Arrays.asList(row)));
                    row[2] = "changed by the setter";
                });
        assertEquals(3, count);
        assertEquals(List.of(Arrays.asList("1", "2", "3"), Arrays.asList("4", null, null), Arrays.asList("5", "6", null)), rows);
    }

    /** The importer reads each record into buffers of its own, so an import started by a row's setter doesn't disturb it. */
    @Test
    void anImportStartedByAParameterSetterKeepsTheOuterRowsIntact() throws SQLException {
        final List<String> values = new ArrayList<>();
        DataTransferUtil.importCsvFrom(new StringReader("a,b\n\"o\"\"1\",x\n\"o\"\"2\",y")).parameterSetter((query, row) -> {
            assertEquals(List.of(List.of("in\"ner", "z")), importRows("c,d\n\"in\"\"ner\",z"));
            values.add(row[0] + row[1]);
        }).to(mockPreparedStatement);
        assertEquals(List.of("o\"1x", "o\"2y"), values);
    }

    /** A source can block, or the next record can be huge too: the values of a consumed row must be collectable by then. */
    @Test
    void theValuesOfAConsumedRowAreReleasedBeforeTheNextRecordIsRead() throws SQLException {
        final AtomicReference<WeakReference<String>> consumed = new AtomicReference<>();
        final Reader source = new Reader() {
            private boolean firstRead = true;

            @Override
            public int read(final char[] buffer, final int offset, final int length) {
                if (firstRead) {
                    firstRead = false;
                    "a,b\n1,value\n".getChars(0, 12, buffer, offset);
                    return 12;
                }

                final WeakReference<String> value = consumed.get();
                for (int i = 0; i < 100 && value.get() != null; i++) {
                    System.gc();
                }
                assertNull(value.get(), "The previous row is still reachable");
                return -1;
            }

            @Override
            public void close() {
                // Nothing to release.
            }
        };

        assertEquals(1,
                DataTransferUtil.importCsvFrom(source).parameterSetter((query, row) -> consumed.set(new WeakReference<>(row[1]))).to(mockPreparedStatement));
    }

    private void assertExtraFieldFailure() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> importRows("a,b\n1,2\n3,\"4\",5\n6,7"));
        assertEquals("CSV data row has more fields than the header's 2 column(s): 3,\"4\",5", failure.getMessage());
        assertInstanceOf(IndexOutOfBoundsException.class, failure.getCause());
    }

    // ===== Undeclared IOException Propagation & File Reader Close Semantics =====

    private static final String FILE_IMPORT_SQL = "INSERT INTO t (id) VALUES (?)";

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }

    @FunctionalInterface
    interface FileImport {
        long run(DataTransferCsvImportTest test, File file, Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter) throws Exception;
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> fileImports() {
        return Stream.of( //
                Arguments.of("importCsv(File, DataSource, String, setter)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockDataSource, FILE_IMPORT_SQL, s)),
                Arguments.of("importCsv(File, Connection, String, int, long, setter)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockConnection, FILE_IMPORT_SQL, 10, 0, s)),
                Arguments.of("importCsv(File, PreparedStatement, setter)", (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockPreparedStatement, s)),
                Arguments.of("importCsv(File, Predicate, PreparedStatement, int, long, setter)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, row -> true, t.mockPreparedStatement, 10, 0, s)),
                Arguments.of("importCsvFrom(File).to(DataSource, String)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockDataSource, FILE_IMPORT_SQL)),
                Arguments.of("importCsvFrom(File).to(Connection, String)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockConnection, FILE_IMPORT_SQL)),
                Arguments.of("importCsvFrom(File).to(PreparedStatement)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockPreparedStatement)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_setterThrowsUndeclaredIOException_propagatesAsItselfAndClosesTheFile(final String name, final FileImport fileImport) throws Exception {
        final File file = File.createTempFile("undeclared_io", ".csv");
        file.deleteOnExit();
        Files.write(file.toPath(), List.of("id", "1", "2"));
        final IOException failure = new IOException("undeclared binding failure");

        final IOException thrown = assertThrows(IOException.class, () -> fileImport.run(this, file, (query, row) -> {
            if ("2".equals(row[0])) {
                throwUndeclared(failure);
            }

            query.setInt(1, Integer.parseInt(row[0]));
        }));

        assertSame(failure, thrown);
        // The queued first row is discarded, the statement is left to its owner.
        verify(mockPreparedStatement).clearBatch();
        // On Windows an open reader would keep the file from being deleted.
        Files.delete(file.toPath());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_succeeds_importsEveryRowAndClosesTheFile(final String name, final FileImport fileImport) throws Exception {
        final File file = File.createTempFile("undeclared_io_ok", ".csv");
        file.deleteOnExit();
        Files.write(file.toPath(), List.of("id", "1", "2"));

        assertEquals(2, fileImport.run(this, file, (query, row) -> query.setInt(1, Integer.parseInt(row[0]))));

        Files.delete(file.toPath());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_missingFile_throwsUncheckedIOException(final String name, final FileImport fileImport) throws Exception {
        final File missing = File.createTempFile("undeclared_io_missing", ".csv");
        assertTrue(missing.delete());

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> fileImport.run(this, missing, (query, row) -> {
            throw new AssertionError("Nothing must be bound");
        }));

        assertTrue(thrown.getCause() instanceof FileNotFoundException, String.valueOf(thrown.getCause()));
        verify(mockDataSource, never()).getConnection();
        verify(mockPreparedStatement, never()).addBatch();
    }

    @SuppressWarnings("deprecation")
    @Test
    void readerImport_setterThrowsUndeclaredIOException_propagatesAsItself() throws Exception {
        final IOException failure = new IOException("undeclared binding failure");
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (query, row) -> throwUndeclared(failure);

        assertSame(failure, assertThrows(IOException.class, () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), mockPreparedStatement, setter)));
        assertSame(failure, assertThrows(IOException.class,
                () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), row -> true, mockPreparedStatement, 10, 0, setter)));
        assertSame(failure,
                assertThrows(IOException.class, () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), mockDataSource, FILE_IMPORT_SQL, setter)));
        assertSame(failure, assertThrows(IOException.class,
                () -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n")).parameterSetter(setter).to(mockPreparedStatement)));
    }

    @Test
    void clearingPendingRowsRethrowsTheBindingInterruptionWithoutSettingTheFlag() throws SQLException {
        final InterruptedException failure = new InterruptedException("binding");
        doAnswer(call -> {
            throw failure;
        }).when(mockPreparedStatement).clearBatch();

        try {
            final StringReader input = new StringReader("id\n1\n2\n");
            assertSame(failure, assertThrows(InterruptedException.class, () -> DataTransferUtil.importCsvFrom(input).parameterSetter((query, row) -> {
                if ("2".equals(row[0])) {
                    throwUndeclared(failure);
                }
                query.setInt(1, 1);
            }).to(mockPreparedStatement)));
            verify(mockPreparedStatement).clearBatch();
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void readerImport_readFails_throwsUncheckedIOException() throws Exception {
        final IOException readFailure = new IOException("read failed");
        final Reader reader = new Reader() {
            @Override
            public int read(final char[] target, final int offset, final int length) throws IOException {
                throw readFailure;
            }

            @Override
            public void close() {
            }
        };

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                () -> DataTransferUtil.importCsv(reader, mockPreparedStatement, (query, row) -> query.setInt(1, 1)));

        assertSame(readFailure, thrown.getCause());
        verify(mockPreparedStatement, never()).addBatch();
    }

    private static Reader readerFailingOnClose(final Throwable closeFailure) {
        return new Reader() {
            @Override
            public int read(final char[] target, final int offset, final int length) {
                return -1;
            }

            @Override
            public void close() throws IOException {
                throwUndeclared(closeFailure);
            }
        };
    }

    private static void closeCsvFileReader(final Reader reader, final Throwable primaryFailure) throws Throwable {
        final Method method = DataTransferUtil.class.getDeclaredMethod("closeCsvFile", java.io.Closeable.class, Throwable.class);
        method.setAccessible(true);

        try {
            method.invoke(null, reader, primaryFailure);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    static Stream<Arguments> closeFailures() {
        return Stream.of(Arguments.of("IOException", new IOException("close failed")),
                Arguments.of("RuntimeException", new IllegalStateException("close failed")), Arguments.of("Error", new Error("close failed")),
                Arguments.of("undeclared SQLException", new SQLException("close failed")),
                Arguments.of("undeclared InterruptedException", new InterruptedException("close failed")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closeFailures")
    void closeCsvFileReader_afterSuccessfulImport_reportsTheCloseFailure(final String name, final Throwable closeFailure) {
        try {
            final Throwable thrown = assertThrows(Throwable.class, () -> closeCsvFileReader(readerFailingOnClose(closeFailure), null));

            if (closeFailure instanceof IOException) {
                assertTrue(thrown instanceof UncheckedIOException, String.valueOf(thrown));
                assertSame(closeFailure, thrown.getCause());
            } else {
                assertSame(closeFailure, thrown);
            }

            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeCsvFileReader_preservesImportFailureOnFatalClose() {
        final SQLException read = new SQLException("read failed");
        final InternalError fatal = new InternalError("close failed");
        assertSame(fatal, assertThrows(InternalError.class, () -> closeCsvFileReader(readerFailingOnClose(fatal), read)));
        assertEquals(List.of(read), List.of(fatal.getSuppressed()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closeFailures")
    void closeCsvFileReader_afterFailedImport_suppressesTheCloseFailure(final String name, final Throwable closeFailure) throws Throwable {
        final SQLException importFailure = new SQLException("import failed");

        try {
            closeCsvFileReader(readerFailingOnClose(closeFailure), importFailure);

            assertEquals(List.of(closeFailure), List.of(importFailure.getSuppressed()));
            assertEquals(closeFailure instanceof InterruptedException, Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeCsvFileReader_closeRethrowsTheImportFailure_keepsItPrimaryWithoutSelfSuppression() throws Throwable {
        final IOException importFailure = new IOException("read failed");

        closeCsvFileReader(readerFailingOnClose(importFailure), importFailure);

        assertEquals(0, importFailure.getSuppressed().length);
    }

    @Test
    void rethrowingAnImportInterruptionDoesNotRestoreItTwice() throws Throwable {
        final InterruptedException failure = new InterruptedException("import");
        try {
            closeCsvFileReader(readerFailingOnClose(failure), failure);
            assertFalse(Thread.currentThread().isInterrupted());
            assertEquals(0, failure.getSuppressed().length);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeCsvFileReader_closeSucceeds_closesTheReaderAndAddsNothing() throws Throwable {
        final StringReader reader = new StringReader("id\n1\n");
        final SQLException importFailure = new SQLException("import failed");

        closeCsvFileReader(reader, importFailure);

        assertEquals(0, importFailure.getSuppressed().length);
        // A closed StringReader rejects reads.
        assertThrows(IOException.class, reader::read);
        closeCsvFileReader(new StringReader(""), null);
    }
}
