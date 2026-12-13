package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;

/**
 * Every {@code DataTransferUtil} entry point that obtains its connection(s) from a {@code DataSource} keeps the transfer's
 * failure primary when releasing a connection fails too, also with an {@link Error}: closing the connection in a plain
 * {@code finally} block let a driver's {@code LinkageError} from {@code Connection.close()} replace the {@link SQLException}
 * of the transfer. The release failure is attached to the transfer's failure as suppressed, and with two data sources both
 * connections are released.
 */
class DataTransferDataSourceReleaseFailureTest extends TestBase {

    private static final String INSERT_SQL = "INSERT INTO t VALUES (?)";
    private static final String SELECT_SQL = "SELECT id FROM s";

    /** A transfer reading from or writing to {@code ds}; {@code csvFile} is an existing one-column CSV file, {@code directory} is empty. */
    @FunctionalInterface
    interface SingleDataSourceTransfer {
        void run(DataSource ds, File csvFile, Path directory) throws Exception;
    }

    @FunctionalInterface
    interface TwoDataSourceTransfer {
        void run(DataSource sourceDs, DataSource targetDs) throws Exception;
    }

    private static final Throwables.BiConsumer<PreparedQuery, String[], SQLException> CSV_ROW_SETTER = (q, row) -> q.setString(1, row[0]);

    private static Arguments single(final String name, final SingleDataSourceTransfer transfer) {
        return Arguments.of(name, transfer);
    }

    private static Arguments two(final String name, final TwoDataSourceTransfer transfer) {
        return Arguments.of(name, transfer);
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> singleDataSourceTransfers() {
        return Stream.of(
                single("importData(Dataset, DataSource, insertSql)", (ds, csvFile, directory) -> DataTransferUtil.importData(oneRow(), ds, INSERT_SQL)),
                single("importData(Iterator, DataSource, insertSql, setter)",
                        (ds, csvFile, directory) -> DataTransferUtil.importData(List.of("x").iterator(), ds, INSERT_SQL, (q, v) -> q.setString(1, v))),
                single("importCsv(Reader, DataSource, insertSql, setter)",
                        (ds, csvFile, directory) -> DataTransferUtil.importCsv(new StringReader("a\n1"), ds, INSERT_SQL, CSV_ROW_SETTER)),
                single("importCsv(File, DataSource, insertSql, setter)",
                        (ds, csvFile, directory) -> DataTransferUtil.importCsv(csvFile, ds, INSERT_SQL, CSV_ROW_SETTER)),
                single("exportCsv(DataSource, selectSql, File)",
                        (ds, csvFile, directory) -> DataTransferUtil.exportCsv(ds, SELECT_SQL, directory.resolve("out.csv").toFile())),
                single("exportCsv(DataSource, selectSql, Writer)", (ds, csvFile, directory) -> DataTransferUtil.exportCsv(ds, SELECT_SQL, new StringWriter())),
                single("importFrom(Dataset).to(DataSource, insertSql)", (ds, csvFile, directory) -> DataTransferUtil.importFrom(oneRow()).to(ds, INSERT_SQL)),
                single("importFrom(Iterator).to(DataSource, insertSql)", (ds, csvFile,
                        directory) -> DataTransferUtil.importFrom(List.of("x").iterator()).parameterSetter((q, v) -> q.setString(1, v)).to(ds, INSERT_SQL)),
                single("importCsvFrom(File).to(DataSource, insertSql)",
                        (ds, csvFile, directory) -> DataTransferUtil.importCsvFrom(csvFile).parameterSetter(CSV_ROW_SETTER).to(ds, INSERT_SQL)),
                single("importCsvFrom(Reader).to(DataSource, insertSql)",
                        (ds, csvFile,
                                directory) -> DataTransferUtil.importCsvFrom(new StringReader("a\n1")).parameterSetter(CSV_ROW_SETTER).to(ds, INSERT_SQL)),
                single("exportCsvFrom(DataSource, selectSql).to(File)",
                        (ds, csvFile, directory) -> DataTransferUtil.exportCsvFrom(ds, SELECT_SQL).to(directory.resolve("out.csv").toFile())),
                single("exportCsvFrom(DataSource, selectSql).to(Writer)",
                        (ds, csvFile, directory) -> DataTransferUtil.exportCsvFrom(ds, SELECT_SQL).to(new StringWriter())));
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> twoDataSourceTransfers() {
        final List<String> columns = List.of("id");

        return Stream.of(
                two("copy(DataSource, DataSource, sourceTable, targetTable, columnNames)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, targetDs, "s", "t", columns)),
                two("copy(DataSource, DataSource, sourceTable, targetTable, columnNames, batchSize)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, targetDs, "s", "t", columns, 10)),
                two("copy(DataSource, selectSql, DataSource, insertSql)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, targetDs, INSERT_SQL)),
                two("copy(DataSource, selectSql, fetchSize, DataSource, insertSql, batchSize)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, 100, targetDs, INSERT_SQL, 10)),
                two("copy(DataSource, selectSql, DataSource, insertSql, setter)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, targetDs, INSERT_SQL, (q, rs) -> q.setObject(1, rs.getObject(1)))),
                two("copy(DataSource, selectSql, fetchSize, DataSource, insertSql, batchSize, interval, setter)",
                        (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, 100, targetDs, INSERT_SQL, 10, 0L,
                                (q, rs) -> q.setObject(1, rs.getObject(1)))),
                two("copyFrom(DataSource, selectSql).to(DataSource, insertSql)",
                        (sourceDs, targetDs) -> DataTransferUtil.copyFrom(sourceDs, SELECT_SQL).to(targetDs, INSERT_SQL)),
                two("copyTable(DataSource, sourceTable).columns(columnNames).to(DataSource, targetTable)",
                        (sourceDs, targetDs) -> DataTransferUtil.copyTable(sourceDs, "s").columns(columns).to(targetDs, "t")));
    }

    private static Dataset oneRow() {
        return Dataset.rows(List.of("id"), new Object[][] { { 1 } });
    }

    private static Connection connection() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("H2");
        when(metaData.getIdentifierQuoteString()).thenReturn("\"");
        when(metaData.getDatabaseProductVersion()).thenReturn("2.2");
        return conn;
    }

    /** A connection whose every statement preparation fails with {@code prepareFailure} and whose close fails with {@code closeFailure}. */
    private static Connection failingConnection(final SQLException prepareFailure, final Throwable closeFailure) throws SQLException {
        final Connection conn = connection();
        when(conn.prepareStatement(anyString())).thenThrow(prepareFailure);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(prepareFailure);
        doThrow(closeFailure).when(conn).close();
        return conn;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleDataSourceTransfers")
    void repeatedDriverFailureWhileClosingDoesNotMaskTheImportOrExportFailure(final String name, final SingleDataSourceTransfer transfer,
            @TempDir final Path directory) throws Exception {
        final File csv = Files.writeString(directory.resolve("in.csv"), "a\n1", StandardCharsets.UTF_8).toFile();
        final SQLException failure = new SQLException("connection lost");
        final DataSource ds = mock(DataSource.class);
        final Connection conn = connection();
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        doThrow(failure).when(stmt).addBatch();
        when(stmt.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenThrow(failure);
        doThrow(failure).when(rows).close();
        doThrow(failure).when(stmt).close();

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            assertSame(failure, assertThrows(SQLException.class, () -> transfer.run(ds, csv, directory)), name);
            assertEquals(0, failure.getSuppressed().length);
        });
        verify(stmt).close();
        verify(conn).close();
        if (name.startsWith("export")) {
            verify(rows).close();
            assertFalse(Files.exists(directory.resolve("out.csv")));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("twoDataSourceTransfers")
    void copyKeepsTheReadFailureAndClosesEveryResourceInOrder(final String name, final TwoDataSourceTransfer transfer) throws SQLException {
        final SQLException failure = new SQLException("read failed");
        final InterruptedException interrupted = new InterruptedException("target close");
        final SQLException sourceClose = new SQLException("source close");
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection source = connection();
        final Connection target = connection();
        final PreparedStatement select = mock(PreparedStatement.class);
        final PreparedStatement insert = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(sourceDs.getConnection()).thenReturn(source);
        when(targetDs.getConnection()).thenReturn(target);
        when(source.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(select);
        when(target.prepareStatement(anyString())).thenReturn(insert);
        when(select.executeQuery()).thenReturn(rows);
        when(rows.next()).thenThrow(failure);
        doThrow(failure).when(rows).close();
        doAnswer(invocation -> {
            throw interrupted;
        }).when(insert).close();
        doThrow(sourceClose).when(select).close();

        try {
            JdbcUtil.runIgnoringSpringTransaction(() -> {
                assertSame(failure, assertThrows(SQLException.class, () -> transfer.run(sourceDs, targetDs)), name);
                assertEquals(List.of(interrupted, sourceClose), Arrays.asList(failure.getSuppressed()));
                assertTrue(Thread.currentThread().isInterrupted());
            });
        } finally {
            Thread.interrupted();
        }
        verify(rows).close();
        verify(insert).close();
        verify(select).close();
        verify(source).close();
        verify(target).close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleDataSourceTransfers")
    void releaseErrorIsSuppressedOnTheTransferFailure(final String name, final SingleDataSourceTransfer transfer, @TempDir final Path directory)
            throws Exception {
        final File csvFile = Files.writeString(directory.resolve("in.csv"), "a\n1", StandardCharsets.UTF_8).toFile();
        final Path outputDirectory = Files.createDirectory(directory.resolve("out"));
        final SQLException prepareFailure = new SQLException("prepare failed");
        final LinkageError closeFailure = new LinkageError("release failed");
        final Connection conn = failingConnection(prepareFailure, closeFailure);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Throwable thrown = assertThrows(Throwable.class, () -> transfer.run(ds, csvFile, outputDirectory), name);

            assertSame(prepareFailure, thrown, name);
            assertEquals(List.of(closeFailure), Arrays.asList(thrown.getSuppressed()), name);
        });

        verify(ds, times(1)).getConnection();
        verify(conn, times(1)).close();
        // An export that failed before reading a row creates no file.
        assertFalse(Files.exists(outputDirectory.resolve("out.csv")), name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("twoDataSourceTransfers")
    void releaseErrorsOfBothConnectionsAreSuppressedOnTheCopyFailure(final String name, final TwoDataSourceTransfer transfer) throws Exception {
        final SQLException prepareFailure = new SQLException("prepare failed");
        final LinkageError sourceCloseFailure = new LinkageError("source release failed");
        final NoClassDefFoundError targetCloseFailure = new NoClassDefFoundError("target release failed");
        final Connection sourceConn = failingConnection(prepareFailure, sourceCloseFailure);
        final Connection targetConn = failingConnection(prepareFailure, targetCloseFailure);
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        when(sourceDs.getConnection()).thenReturn(sourceConn);
        when(targetDs.getConnection()).thenReturn(targetConn);

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Throwable thrown = assertThrows(Throwable.class, () -> transfer.run(sourceDs, targetDs), name);

            assertSame(prepareFailure, thrown, name);
            // The source is released first; the target is released although releasing the source failed with an Error.
            assertEquals(List.of(sourceCloseFailure, targetCloseFailure), Arrays.asList(thrown.getSuppressed()), name);
        });

        verify(sourceConn, times(1)).close();
        verify(targetConn, times(1)).close();
    }
}
