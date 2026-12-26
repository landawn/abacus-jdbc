package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;

public class DataTransferArgumentValidationTest extends TestBase {

    @Test
    void datasetOverloadsRejectNullBeforeAccessingResources() {
        final Connection conn = mock(Connection.class);
        final DataSource dataSource = mock(DataSource.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        assertArgument("dataset", () -> DataTransferUtil.importData(null, conn, "INSERT INTO users VALUES (?)"));
        assertArgument("dataset", () -> DataTransferUtil.importData(null, dataSource, "INSERT INTO users VALUES (?)"));
        assertArgument("dataset", () -> DataTransferUtil.importData(null, stmt));
        verifyNoInteractions(conn, dataSource, stmt);

        final Dataset unusedDataset = spy(Dataset.rows(List.of("id"), new Object[0][]));
        assertArgument("conn", () -> DataTransferUtil.importData(unusedDataset, (Connection) null, "INSERT INTO users VALUES (?)"));
        assertArgument("stmt", () -> DataTransferUtil.importData(unusedDataset, (PreparedStatement) null));
        verifyNoInteractions(unusedDataset);
    }

    @Test
    void importsRejectNullConnectionsEvenWhenThereAreNoRows() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final String sql = "INSERT INTO users VALUES (?)";
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> setter = (stmt, row) -> {
        };

        assertArgument("conn", () -> DataTransferUtil.importData(dataset, (Connection) null, sql));
        assertArgument("conn", () -> DataTransferUtil.importData(dataset, List.of("id"), null, sql));
        assertArgument("conn", () -> DataTransferUtil.importData(dataset, null, sql, setter));
        assertArgument("conn", () -> DataTransferUtil.importData(Collections.emptyIterator(), null, sql, 1, 0, (stmt, row) -> {
        }));
        assertArgument("conn", () -> DataTransferUtil.importCsv(new File("unused.csv"), null, sql, 1, 0, (stmt, row) -> {
        }));
        assertArgument("conn", () -> DataTransferUtil.importFrom(dataset).to((Connection) null, sql));
        assertArgument("conn", () -> DataTransferUtil.importFrom(Collections.emptyIterator()).parameterSetter((stmt, row) -> {
        }).to((Connection) null, sql));
    }

    @Test
    void exportsRejectRequiredNullResourcesBeforeTouchingOutput() {
        final File file = mock(File.class);
        final StringWriter writer = new StringWriter();

        assertArgument("conn", () -> DataTransferUtil.exportCsv((Connection) null, "SELECT 1", file));
        assertArgument("conn", () -> DataTransferUtil.exportCsv((Connection) null, "SELECT 1", writer));
        assertArgument("stmt", () -> DataTransferUtil.exportCsv((PreparedStatement) null, file));
        assertEquals("", writer.toString());
        verifyNoInteractions(file);
    }

    @Test
    void copyChecksConnectionsInSignatureOrderWithoutExecutingSql() {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);

        assertArgument("sourceConn", () -> DataTransferUtil.copy((Connection) null, "SELECT 1", target, "INSERT INTO users VALUES (?)"));
        assertArgument("targetConn", () -> DataTransferUtil.copy(source, "SELECT 1", null, "INSERT INTO users VALUES (?)"));
        assertArgument("targetConn", () -> DataTransferUtil.copyFrom(source, "SELECT 1").to(null, "INSERT INTO users VALUES (?)"));
        verifyNoInteractions(source, target);
    }

    @Test
    void copyRejectsNullOrBlankSqlBeforeAcquiringConnections() {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final String select = "SELECT id FROM users";
        final String insert = "INSERT INTO users_copy VALUES (?)";
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (query, rs) -> {
        };

        for (final String bad : new String[] { null, "", "  " }) {
            assertArgument("selectSql", () -> DataTransferUtil.copy(sourceDs, bad, targetDs, insert));
            assertArgument("insertSql", () -> DataTransferUtil.copy(sourceDs, select, targetDs, bad));
            assertArgument("selectSql", () -> DataTransferUtil.copy(sourceDs, bad, 10, targetDs, insert, 10));
            assertArgument("insertSql", () -> DataTransferUtil.copy(sourceDs, select, targetDs, bad, setter));
            assertArgument("insertSql", () -> DataTransferUtil.copy(sourceDs, select, 10, targetDs, bad, 10, 0, setter));
            assertArgument("selectSql", () -> DataTransferUtil.copy(source, bad, target, insert));
            assertArgument("insertSql", () -> DataTransferUtil.copy(source, select, target, bad));
            assertArgument("insertSql", () -> DataTransferUtil.copy(source, select, 10, target, bad, 10));
            assertArgument("selectSql", () -> DataTransferUtil.copy(source, bad, target, insert, setter));
            assertArgument("selectSql", () -> DataTransferUtil.copy(source, bad, 10, target, insert, 10, 0, setter));
            assertArgument("selectSql", () -> DataTransferUtil.copyFrom(sourceDs, bad));
            assertArgument("selectSql", () -> DataTransferUtil.copyFrom(source, bad));
            assertArgument("insertSql", () -> DataTransferUtil.copyFrom(sourceDs, select).to(targetDs, bad));
            assertArgument("insertSql", () -> DataTransferUtil.copyFrom(source, select).to(target, bad));
        }

        verifyNoInteractions(source, target, sourceDs, targetDs);
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void importsRejectNullOrBlankInsertSqlBeforeAcquiringConnectionsOrReadingInput() {
        final Connection conn = mock(Connection.class);
        final DataSource dataSource = mock(DataSource.class);
        final Iterator<Object> iter = mock(Iterator.class);
        final Reader reader = mock(Reader.class);
        final File missingFile = new File("missing-import-input.csv");
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[][] { { 1 } });
        final List<String> columns = List.of("id");
        final Predicate<Object[]> filter = row -> true;
        final Map<String, Type> types = Map.of();
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> rowSetter = (query, row) -> {
        };
        final Throwables.BiConsumer<PreparedQuery, Object, SQLException> iterSetter = (query, element) -> {
        };
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> csvSetter = (query, row) -> {
        };

        for (final String bad : new String[] { null, "", "  " }) {
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, dataSource, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, conn, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, columns, conn, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, columns, conn, bad, 10, 0));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, columns, filter, conn, bad, 10, 0));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, conn, bad, types));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, conn, bad, 10, 0, types));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, filter, conn, bad, 10, 0, types));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, conn, bad, rowSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, conn, bad, 10, 0, rowSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importData(dataset, filter, conn, bad, 10, 0, rowSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importData(iter, dataSource, bad, iterSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importData(iter, conn, bad, 10, 0, iterSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importCsv(missingFile, dataSource, bad, csvSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importCsv(missingFile, conn, bad, 10, 0, csvSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importCsv(reader, dataSource, bad, csvSetter));
            assertArgument("insertSql", () -> DataTransferUtil.importFrom(dataset).to(dataSource, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importFrom(dataset).to(conn, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importFrom(iter).parameterSetter(iterSetter).to(dataSource, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importFrom(iter).parameterSetter(iterSetter).to(conn, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importCsvFrom(reader).parameterSetter(csvSetter).to(dataSource, bad));
            assertArgument("insertSql", () -> DataTransferUtil.importCsvFrom(missingFile).parameterSetter(csvSetter).to(conn, bad));
        }

        verifyNoInteractions(conn, dataSource, iter, reader);
    }

    @Test
    void setterRejectsNullResourcesEvenAfterCachingAnEmptyResultShape() throws Exception {
        final PreparedQuery query = new PreparedQuery(mock(PreparedStatement.class));
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil
                .newResultSetParameterSetter((resultSet, index) -> resultSet.getObject(index));

        assertArgument("stmt", () -> setter.accept(null, rs));
        verifyNoInteractions(rs);
        setter.accept(query, rs);
        assertArgument("rs", () -> setter.accept(query, null));
    }

    @Test
    void optionalNullColumnConfigurationStillUsesDefaults() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        assertEquals(0, DataTransferUtil.importFrom(dataset).columns(null).columnTypes(null).to(stmt));
        verifyNoInteractions(stmt);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidBatchConfigurations")
    void invalidBatchConfigurationIsRejected(final String name, final BatchOperation action) {
        assertArgument("batchSize", () -> action.run(0, 0));
        assertArgument("batchIntervalInMillis", () -> action.run(1, -1));
    }

    private static java.util.stream.Stream<Arguments> invalidBatchConfigurations() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final Connection conn = mock(Connection.class);
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedStatement target = mock(PreparedStatement.class);
        final Iterator<Object> iter = Collections.emptyIterator();
        final File file = new File("unused.csv");
        final Reader reader = new java.io.StringReader("id\n");
        final Predicate<Object[]> filter = row -> true;
        final Predicate<String[]> csvFilter = row -> true;
        final String sql = "INSERT INTO users VALUES (?)";
        final String select = "SELECT id FROM users";
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> rowSetter = (query, row) -> {
        };
        final Throwables.BiConsumer<PreparedQuery, Object, SQLException> iterSetter = (query, row) -> {
        };
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> csvSetter = (query, row) -> {
        };
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> copySetter = (query, rs) -> {
        };

        return java.util.stream.Stream.of(
                batchCase("filtered dataset with types through connection",
                        (size, delay) -> DataTransferUtil.importData(dataset, filter, conn, sql, size, delay, Map.of())),
                batchCase("filtered dataset with custom setter through connection",
                        (size, delay) -> DataTransferUtil.importData(dataset, filter, conn, sql, size, delay, rowSetter)),
                batchCase("selected filtered dataset through statement",
                        (size, delay) -> DataTransferUtil.importData(dataset, List.of("id"), filter, stmt, size, delay)),
                batchCase("filtered dataset with types through statement",
                        (size, delay) -> DataTransferUtil.importData(dataset, filter, stmt, size, delay, Map.of())),
                batchCase("filtered dataset with custom setter through statement",
                        (size, delay) -> DataTransferUtil.importData(dataset, filter, stmt, size, delay, rowSetter)),
                batchCase("iterator through connection", (size, delay) -> DataTransferUtil.importData(iter, conn, sql, size, delay, iterSetter)),
                batchCase("iterator through statement", (size, delay) -> DataTransferUtil.importData(iter, stmt, size, delay, iterSetter)),
                batchCase("CSV file through connection", (size, delay) -> DataTransferUtil.importCsv(file, conn, sql, size, delay, csvSetter)),
                batchCase("filtered CSV file through statement", (size, delay) -> DataTransferUtil.importCsv(file, csvFilter, stmt, size, delay, csvSetter)),
                batchCase("filtered CSV reader through statement",
                        (size, delay) -> DataTransferUtil.importCsv(reader, csvFilter, stmt, size, delay, csvSetter)),
                batchCase("copy through data sources", (size, delay) -> DataTransferUtil.copy(sourceDs, select, 10, targetDs, sql, size, delay, copySetter)),
                batchCase("copy through connections", (size, delay) -> DataTransferUtil.copy(conn, select, 10, conn, sql, size, delay, copySetter)),
                batchCase("copy through statements", (size, delay) -> DataTransferUtil.copy(stmt, target, size, delay, copySetter)));
    }

    @Test
    void buildersRejectZeroBatchSizeBeforeAccessingResources() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final Connection conn = mock(Connection.class);
        final DataSource source = mock(DataSource.class);
        final DataSource target = mock(DataSource.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Iterator<?> rows = mock(Iterator.class);

        assertArgument("batchSize", () -> DataTransferUtil.importFrom(dataset).batchSize(0).to(stmt));
        assertArgument("batchSize", () -> DataTransferUtil.importFrom(rows).batchSize(0).parameterSetter((query, row) -> query.setObject(1, row)).to(stmt));
        assertArgument("batchSize", () -> DataTransferUtil.copyTable(source, "users").columns(List.of()).batchSize(0).to(target, "archive"));
        assertArgument("batchSize", () -> DataTransferUtil.copyTable(conn, "users").columns(null).batchSize(0).to(conn, "archive"));

        verifyNoInteractions(conn, source, target, stmt, rows);
    }

    @Test
    void buildersRejectMissingSources() {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        final IllegalStateException importFailure = assertThrows(IllegalStateException.class,
                () -> new DataTransferUtil.RowImportBuilder<Object>(null, null, null).to(stmt));
        assertTrue(importFailure.getMessage().contains("Exactly one of 'iter', 'reader' or 'file'"));

        final IllegalStateException exportFailure = assertThrows(IllegalStateException.class,
                () -> new DataTransferUtil.CsvExportBuilder(null, null, null, null, null).to(new StringWriter()));
        assertTrue(exportFailure.getMessage().contains("Exactly one of 'dataSource', 'conn', 'stmt' or 'rs'"));
    }

    @Test
    void importRejectsMissingColumnInMultiColumnSelection() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final Connection conn = mock(Connection.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(dataset, List.of("id", "missing"), conn, "INSERT INTO users VALUES (?, ?)"));

        assertTrue(failure.getMessage().contains("Column 'missing' is not found"));
        verifyNoInteractions(conn);
    }

    @Test
    void exportCsvWrapsOutputOpenFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final File output = new File("target/missing-parent-" + System.nanoTime() + "/output.csv");

        final java.io.UncheckedIOException failure = assertThrows(java.io.UncheckedIOException.class, () -> DataTransferUtil.exportCsv(rs, output));

        assertTrue(failure.getCause() instanceof java.io.IOException);
    }

    @Test
    void copyWithEmptyColumnsDelegatesToAllColumnOverload() throws SQLException {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final SQLException failure = new SQLException("stop after delegation");
        when(sourceDs.getConnection()).thenThrow(failure);

        final org.springframework.jdbc.CannotGetJdbcConnectionException thrown = assertThrows(org.springframework.jdbc.CannotGetJdbcConnectionException.class,
                () -> DataTransferUtil.copy(sourceDs, targetDs, "users", "users_copy", List.of(), 1));

        assertEquals(failure, thrown.getCause());
    }

    @Test
    @SuppressWarnings("deprecation")
    void importDataWithColumnNamesValidatesScalarArgumentsBeforeDataset() {
        final Dataset unusedDataset = spy(Dataset.rows(List.of("id"), new Object[0][]));
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Predicate<Object[]> acceptAll = row -> true;
        final List<String> columns = List.of("id");
        final String sql = "INSERT INTO t VALUES (?)";

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, acceptAll, (Connection) null, sql, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, null, conn, sql, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, acceptAll, conn, " ", 10, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, acceptAll, conn, sql, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, acceptAll, (PreparedStatement) null, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, null, stmt, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(unusedDataset, columns, acceptAll, stmt, 10, -1));

        verifyNoInteractions(unusedDataset, conn, stmt);
    }

    @Test
    @SuppressWarnings("deprecation")
    void importCsvFileValidatesInMemoryArgumentsBeforeTouchingFile() {
        final File file = mock(File.class);
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (q, r) -> {
        };

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, (DataSource) null, "INSERT INTO t VALUES (?)", setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, ds, " ", setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, ds, "INSERT INTO t VALUES (?)", null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, (Connection) null, "INSERT INTO t VALUES (?)", 10, 0, setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, conn, "INSERT INTO t VALUES (?)", 0, 0, setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, null, stmt, 10, 0, setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, row -> true, (PreparedStatement) null, 10, 0, setter));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(file, row -> true, stmt, 10, -1, setter));

        verifyNoInteractions(file, ds, conn, stmt);
    }

    @Test
    void importCsvFromFile_invalidTargetArgument_rejectedBeforeTouchingFile(@TempDir final Path dir) {
        final File file = mock(File.class);
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final String sql = "INSERT INTO t VALUES (?)";
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (q, r) -> {
        };

        assertArgument("targetDataSource", () -> DataTransferUtil.importCsvFrom(file).parameterSetter(setter).to((DataSource) null, sql));
        assertArgument("insertSql", () -> DataTransferUtil.importCsvFrom(file).parameterSetter(setter).to(ds, " "));
        assertArgument("conn", () -> DataTransferUtil.importCsvFrom(file).parameterSetter(setter).to((Connection) null, sql));
        assertArgument("insertSql", () -> DataTransferUtil.importCsvFrom(file).parameterSetter(setter).to(conn, null));
        assertArgument("stmt", () -> DataTransferUtil.importCsvFrom(file).parameterSetter(setter).to((PreparedStatement) null));
        verifyNoInteractions(file, ds, conn);

        // As for the positional overloads, an invalid target argument is reported even when the file is a directory.
        final File directory = dir.toFile();
        assertArgument("targetDataSource", () -> DataTransferUtil.importCsv(directory, (DataSource) null, sql, setter));
        assertArgument("targetDataSource", () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(setter).to((DataSource) null, sql));
        assertArgument("conn", () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(setter).to((Connection) null, sql));
        assertArgument("stmt", () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(setter).to((PreparedStatement) null));
        assertArgument("'file' must not be a directory", () -> DataTransferUtil.importCsvFrom(directory).parameterSetter(setter).to(ds, sql));
        verifyNoInteractions(ds);
    }

    @Test
    void datasetImportBuilderValidatesTargetArgumentsBeforeAccessingDataset() {
        final Dataset mockDataset = spy(Dataset.rows(List.of("col1"), new Object[0][]));
        final DataTransferUtil.DatasetImportBuilder builder = DataTransferUtil.importFrom(mockDataset).columns(List.of("col1"));

        final IllegalArgumentException dsError = assertThrows(IllegalArgumentException.class, () -> builder.to((DataSource) null, "INSERT INTO t VALUES (?)"));
        assertTrue(dsError.getMessage().contains("targetDataSource"), dsError.getMessage());
        assertThrows(IllegalArgumentException.class, () -> builder.to((Connection) null, "INSERT INTO t VALUES (?)"));
        assertThrows(IllegalArgumentException.class, () -> builder.to((PreparedStatement) null));
        assertThrows(IllegalArgumentException.class, () -> builder.to(mock(Connection.class), " "));

        verifyNoInteractions(mockDataset);
    }

    @Test
    void buildersRejectNegativeBatchInterval() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(List.of("x").iterator()).batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyFrom(stmt).batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).batchInterval(Duration.ofNanos(-1)));
    }

    @Test
    void rowImportBuilderRequiresParameterSetter() {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(List.of("x").iterator()).to(stmt));
        assertTrue(failure.getMessage().contains("parameterSetter"), failure.getMessage());
    }

    @Test
    @SuppressWarnings("deprecation")
    void exportCsv_rejectsParameterizedSelectSqlBeforeOpeningResources() throws IOException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final File unusedFile = new File("non_existent_parent_dir_xyz/unused.csv");

        final List<Executable> exports = Arrays.asList(() -> DataTransferUtil.exportCsv(ds, "SELECT * FROM users WHERE id = ?", unusedFile),
                () -> DataTransferUtil.exportCsv(ds, "SELECT * FROM users WHERE id = :id", new StringWriter()),
                () -> DataTransferUtil.exportCsv(conn, "SELECT * FROM users WHERE id = ?", Collections.singletonList("id"), unusedFile),
                () -> DataTransferUtil.exportCsv(conn, "SELECT * FROM users WHERE id = :id", new StringWriter()),
                () -> DataTransferUtil.exportCsvFrom(ds, "SELECT * FROM users WHERE id = ?").to(unusedFile),
                () -> DataTransferUtil.exportCsvFrom(conn, "SELECT * FROM users WHERE id = :id").to(new StringWriter()));

        for (final Executable export : exports) {
            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, export);
            assertTrue(thrown.getMessage().contains("'selectSql' must not contain parameter placeholders"), thrown.getMessage());
        }

        verifyNoInteractions(ds, conn);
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

    @FunctionalInterface
    private interface BatchOperation {
        void run(int size, long interval) throws SQLException;
    }

    private static Arguments batchCase(final String name, final BatchOperation action) {
        return Arguments.of(name, action);
    }

    private static void assertArgument(final String parameterName, final Executable action) {
        assertTrue(assertThrows(IllegalArgumentException.class, action).getMessage().contains(parameterName));
    }
}
