package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;

/**
 * End-to-end integration coverage for {@link DataTransferUtil} table-to-table {@code copy} and CSV
 * {@code importCsv}/{@code exportCsv} bodies, backed by a real in-memory H2 database. The existing
 * {@code DataTransferUtilTest} mocks the {@code DataSource}/{@code Connection}, so the SQL-generating
 * helpers ({@code generateSelectSql}/{@code generateInsertSql}), the streaming copy loop and the
 * file-based CSV round-trip never actually execute. This test drives them against live tables.
 */
@Tag("integration")
@TestInstance(Lifecycle.PER_CLASS)
public class DataTransferUtilIntegrationTest extends TestBase {

    private DataSource ds;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:jdbcutils_it;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS copy_src (id BIGINT PRIMARY KEY, name VARCHAR(64), amount DOUBLE)");
            st.execute("CREATE TABLE IF NOT EXISTS copy_tgt (id BIGINT PRIMARY KEY, name VARCHAR(64), amount DOUBLE)");
            st.execute("CREATE TABLE IF NOT EXISTS csv_tgt (id BIGINT PRIMARY KEY, name VARCHAR(64), amount DOUBLE)");
        }
    }

    @AfterAll
    public void dropDb() throws SQLException {
        try (com.zaxxer.hikari.HikariDataSource pool = (com.zaxxer.hikari.HikariDataSource) ds;
             Connection conn = pool.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS copy_src");
            st.execute("DROP TABLE IF EXISTS copy_tgt");
            st.execute("DROP TABLE IF EXISTS csv_tgt");
        }
    }

    @BeforeEach
    public void seed() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE copy_src");
            st.execute("TRUNCATE TABLE copy_tgt");
            st.execute("TRUNCATE TABLE csv_tgt");
            st.execute("INSERT INTO copy_src (id, name, amount) VALUES (1, 'Alice', 10.5), (2, 'Bob', 20.0), (3, 'Cara', 30.25)");
        }
    }

    private long count(final String table) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // copy(sourceConn, targetConn, sourceTable, targetTable) — schema-derived (metadata) copy path.
    @Test
    public void testCopy_TableToTable_AllColumns() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copy(src, tgt, "copy_src", "copy_tgt");
            assertEquals(3, copied);
        }
        assertEquals(3, count("copy_tgt"));
    }

    @Test
    public void testCopy_AllColumnsRejectsCaseSensitiveColumnNames() throws SQLException {
        try (Connection source = ds.getConnection();
             Connection target = ds.getConnection();
             Statement stmt = source.createStatement()) {
            stmt.execute("CREATE TABLE copy_case_src (\"MixedCase\" INT, \"lowercase\" INT, ordinary INT)");
            stmt.execute("CREATE TABLE copy_case_tgt (ordinary INT, \"lowercase\" INT, \"MixedCase\" INT)");
            try {
                stmt.execute("INSERT INTO copy_case_src VALUES (11, 22, 33)");
                assertTrue(assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(source, "copy_case_src").to(target, "copy_case_tgt"))
                        .getMessage()
                        .contains("MixedCase"));
                assertTrue(
                        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(ds, "copy_case_src").to(ds, "copy_case_tgt")).getMessage()
                                .contains("MixedCase"));
                try (ResultSet rows = stmt.executeQuery("SELECT \"MixedCase\", \"lowercase\", ordinary FROM copy_case_tgt")) {
                    assertFalse(rows.next());
                }
            } finally {
                stmt.execute("DROP TABLE copy_case_src");
                stmt.execute("DROP TABLE copy_case_tgt");
            }
        }
    }

    @Test
    public void testCopy_AllColumnsBetweenOppositeIdentifierFoldingRules() throws SQLException {
        for (final boolean sourceUsesLowerCase : new boolean[] { false, true }) {
            final String sourceOptions = sourceUsesLowerCase ? ";DATABASE_TO_LOWER=TRUE" : "";
            final String targetOptions = sourceUsesLowerCase ? "" : ";DATABASE_TO_LOWER=TRUE";
            try (Connection source = DriverManager.getConnection("jdbc:h2:mem:copy_fold_source" + sourceOptions);
                 Connection target = DriverManager.getConnection("jdbc:h2:mem:copy_fold_target" + targetOptions);
                 Statement sourceStatement = source.createStatement();
                 Statement targetStatement = target.createStatement()) {
                sourceStatement.execute("CREATE TABLE copy_fold_src (id INT, amount_value INT)");
                targetStatement.execute("CREATE TABLE copy_fold_tgt (amount_value INT, id INT)");
                sourceStatement.execute("INSERT INTO copy_fold_src VALUES (11, 22)");

                // Source column order must survive target reordering and the opposite unquoted-case folding rule.
                assertEquals(1, DataTransferUtil.copyTable(source, "copy_fold_src").to(target, "copy_fold_tgt"));

                try (ResultSet rows = targetStatement.executeQuery("SELECT id, amount_value FROM copy_fold_tgt")) {
                    assertTrue(rows.next());
                    assertEquals(11, rows.getInt(1));
                    assertEquals(22, rows.getInt(2));
                    assertFalse(rows.next());
                }
            }
        }
    }

    @Test
    public void testCopy_AllColumnsRejectsLiteralMetadataNames() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            final String columns = "(\"a.b\" INT, \"\"\"quoted\"\"\" INT, \" padded \" INT)";
            stmt.execute("CREATE TABLE copy_literal_src " + columns);
            stmt.execute("CREATE TABLE copy_literal_tgt " + columns);
            try {
                stmt.execute("INSERT INTO copy_literal_src VALUES (11, 22, 33)");
                assertTrue(assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(conn, "copy_literal_src").to(conn, "copy_literal_tgt"))
                        .getMessage()
                        .contains("a.b"));
                try (ResultSet rs = stmt.executeQuery("SELECT * FROM copy_literal_tgt")) {
                    assertFalse(rs.next());
                }
            } finally {
                stmt.execute("DROP TABLE copy_literal_src");
                stmt.execute("DROP TABLE copy_literal_tgt");
            }
        }
    }

    // copy(..., selectColumnNames = null) drives the empty-columns branch of generateSelectSql/generateInsertSql.
    @Test
    public void testCopy_TableToTable_NullColumns_GeneratesFullSql() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copy(src, tgt, "copy_src", "copy_tgt", (Collection<String>) null);
            assertEquals(3, copied);
        }
        assertEquals(3, count("copy_tgt"));
    }

    // copy(..., explicit columns) drives the non-empty column loops of generateSelectSql/generateInsertSql.
    @Test
    public void testCopy_TableToTable_ExplicitColumns() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copy(src, tgt, "copy_src", "copy_tgt", List.of("id", "name", "amount"));
            assertEquals(3, copied);
        }
        assertEquals(3, count("copy_tgt"));
    }

    // copy(sourceConn, selectSql, targetConn, insertSql, stmtSetter) — the custom-stmtSetter streaming copy loop.
    @Test
    public void testCopy_SelectInsertSql_WithStmtSetter() throws SQLException {
        final String selectSql = "SELECT id, name, amount FROM copy_src";
        final String insertSql = "INSERT INTO copy_tgt (id, name, amount) VALUES (?, ?, ?)";

        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copy(src, selectSql, tgt, insertSql, (pq, rs) -> {
                pq.setLong(1, rs.getLong(1));
                pq.setString(2, rs.getString(2));
                pq.setDouble(3, rs.getDouble(3));
            });
            assertEquals(3, copied);
        }
        assertEquals(3, count("copy_tgt"));
    }

    // exportCsv(rs, selectColumnNames, File) then importCsv(File, conn, insertSql, batchSize, interval, stmtSetter):
    // exercises both file-based CSV bodies as a round-trip.
    @Test
    public void testExportThenImportCsv_RoundTrip() throws SQLException, java.io.IOException {
        final File csv = File.createTempFile("jdbcutils_it_", ".csv");
        csv.deleteOnExit();

        try (Connection conn = ds.getConnection();
             // Quoted aliases keep the result-set column labels lower-case so they match selectColumnNames
             // (H2 upper-cases unquoted identifiers).
             PreparedStatement st = conn.prepareStatement("SELECT id AS \"id\", name AS \"name\", amount AS \"amount\" FROM copy_src ORDER BY id");
             ResultSet rs = st.executeQuery()) {
            final long exported = DataTransferUtil.exportCsv(rs, List.of("id", "name", "amount"), csv);
            assertEquals(3, exported);
        }

        assertTrue(csv.length() > 0L);

        try (Connection conn = ds.getConnection()) {
            final long imported = DataTransferUtil.importCsv(csv, conn, "INSERT INTO csv_tgt (id, name, amount) VALUES (?, ?, ?)", 100, 0L, (pq, row) -> {
                pq.setLong(1, Long.parseLong(row[0]));
                pq.setString(2, row[1]);
                pq.setDouble(3, Double.parseDouble(row[2]));
            });
            assertEquals(3, imported);
        }

        assertEquals(3, count("csv_tgt"));

        // The round-tripped values survived: id=1 still maps to name "Alice".
        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT name FROM csv_tgt WHERE id = 1");
             ResultSet rs = st.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("Alice", rs.getString(1));
        }
    }

    @Test
    void loggingFailureDoesNotReportAnAlreadyCommittedImportAsFailed() throws SQLException {
        final AtomicInteger failures = new AtomicInteger();
        FailingLogAppender.withLoggerFailingOn(DataTransferUtil.class, "Imported CSV data rows", failures, () -> {
            final long imported = assertDoesNotThrow(() -> DataTransferUtil.importCsvFrom(new java.io.StringReader("id,name,amount\n1,Alice,3.5"))
                    .parameterSetter((query, row) -> query.setLong(1, Long.parseLong(row[0])).setString(2, row[1]).setDouble(3, Double.parseDouble(row[2])))
                    .to(ds, CSV_INSERT_SQL));
            assertEquals(1, imported);
        });
        assertEquals(1, failures.get());
        assertEquals("Alice", nameOf(1));
    }

    // BUG FIX: exportCsv writes a value containing a line break as one quoted field spanning lines; importCsv read one
    // physical line per row, so re-importing that CSV failed with ParsingException. The value must round-trip intact.
    @Test
    public void testExportThenImportCsv_RoundTripsLineBreakInValue() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("INSERT INTO copy_src (id, name, amount) VALUES (4, 'two' || CHAR(13) || CHAR(10) || 'lines', 1.0)");
        }

        final java.io.StringWriter csv = new java.io.StringWriter();
        assertEquals(4, DataTransferUtil.exportCsv(ds, "SELECT id, name, amount FROM copy_src ORDER BY id", csv));

        final long imported = DataTransferUtil.importCsvFrom(new java.io.StringReader(csv.toString())).parameterSetter((pq, row) -> {
            pq.setLong(1, Long.parseLong(row[0]));
            pq.setString(2, row[1]);
            pq.setDouble(3, Double.parseDouble(row[2]));
        }).to(ds, CSV_INSERT_SQL);

        assertEquals(4, imported);
        assertEquals("two\r\nlines", nameOf(4));
        assertEquals("Alice", nameOf(1));
    }

    // exportCsv(rs, selectColumnNames, File) onto a fresh (non-existent) path drives the createNewFile branch.
    @Test
    public void testExportCsv_CreatesNewFile() throws SQLException, java.io.IOException {
        final File dir = java.nio.file.Files.createTempDirectory("jdbcutils_it_").toFile();
        final File csv = new File(dir, "fresh_export.csv");
        csv.deleteOnExit();
        dir.deleteOnExit();

        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT id AS \"id\", name AS \"name\", amount AS \"amount\" FROM copy_src");
             ResultSet rs = st.executeQuery()) {
            final long exported = DataTransferUtil.exportCsv(rs, List.of("id", "name", "amount"), csv);
            assertEquals(3, exported);
        }

        assertTrue(csv.exists());
        assertTrue(csv.length() > 0L);
    }

    private static final String CSV_INSERT_SQL = "INSERT INTO csv_tgt (id, name, amount) VALUES (?, ?, ?)";

    private Dataset threeRowDataset() {
        return Dataset.rows(List.of("id", "name", "amount"), new Object[][] { { 1L, "Alice", 10.5 }, { 2L, "Bob", 20.0 }, { 3L, "Cara", 30.25 } });
    }

    private String nameOf(final long id) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT name FROM csv_tgt WHERE id = ?")) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // importFrom(dataset).to(dataSource, insertSql) — default all-columns path.
    @Test
    public void testImportFrom_AllColumns_IntoDataSource() throws SQLException {
        final int imported = DataTransferUtil.importFrom(threeRowDataset()).to(ds, CSV_INSERT_SQL);

        assertEquals(3, imported);
        assertEquals(3, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
    }

    // importFrom(dataset).columns(..).filter(..).batchSize(..).to(conn, insertSql)
    @Test
    public void testImportFrom_SelectColumns_Filter_BatchSize() throws SQLException {
        try (Connection conn = ds.getConnection()) {
            final int imported = DataTransferUtil.importFrom(threeRowDataset())
                    .columns(List.of("id", "name", "amount"))
                    .filter(row -> ((Double) row[2]) >= 20.0) // drops Alice (10.5)
                    .batchSize(1)
                    .to(conn, CSV_INSERT_SQL);

            assertEquals(2, imported);
        }

        assertEquals(2, count("csv_tgt"));
    }

    // importFrom(dataset).parameterSetter(..).to(stmt) — custom parameter binding, terminal PreparedStatement.
    @Test
    public void testImportFrom_StmtSetter_IntoStatement() throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(CSV_INSERT_SQL)) {
            final int imported = DataTransferUtil.importFrom(threeRowDataset()).parameterSetter((pq, row) -> {
                pq.setLong(1, (Long) row[0]);
                pq.setString(2, ((String) row[1]).toUpperCase());
                pq.setDouble(3, (Double) row[2]);
            }).to(stmt);

            assertEquals(3, imported);
        }

        assertEquals(3, count("csv_tgt"));
        assertEquals("ALICE", nameOf(1));
    }

    // importFrom(dataset).columnTypes(..).to(dataSource, insertSql) — type-mapped value binding.
    @SuppressWarnings("rawtypes")
    @Test
    public void testImportFrom_ColumnTypeMap() throws SQLException {
        final Map<String, Type> columnTypeMap = Map.of("id", Type.of(Long.class), "name", Type.of(String.class), "amount", Type.of(Double.class));

        final int imported = DataTransferUtil.importFrom(threeRowDataset()).columnTypes(columnTypeMap).to(ds, CSV_INSERT_SQL);

        assertEquals(3, imported);
        assertEquals(3, count("csv_tgt"));
    }

    // A column-type map only overrides the columns it names: every other column must be bound by its value's runtime
    // type exactly as the map-less overload binds it, not handed raw to PreparedStatement.setObject.
    @SuppressWarnings({ "rawtypes", "deprecation" })
    @Test
    public void testImportData_ColumnTypeMap_UnmappedColumnsBindLikeMapLessOverload() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name", "amount"), new Object[][] { { 1L, java.time.DayOfWeek.MONDAY, 10.5 } });

        try (Connection conn = ds.getConnection()) {
            assertEquals(1, DataTransferUtil.importData(dataset, conn, CSV_INSERT_SQL, Map.<String, Type> of("id", Type.of(Long.class))));
        }

        assertEquals("MONDAY", nameOf(1));
    }

    // Importing reads rows by index and must not move the caller's Dataset cursor (a shared, frozen Dataset may be
    // imported by several threads at once, and a moved cursor would make them read each other's rows).
    @Test
    public void testImportData_DoesNotMoveDatasetCursor() throws SQLException {
        final Dataset dataset = threeRowDataset();
        dataset.moveToRow(1);

        assertEquals(3, DataTransferUtil.importData(dataset, ds, CSV_INSERT_SQL));

        assertEquals(1, dataset.currentRowIndex());
        assertEquals("Bob", dataset.get("name"));
        assertEquals("Cara", nameOf(3));
    }

    // Every Dataset import strategy (selected columns, column-type map, custom setter; each with a filter) shares the
    // index-based row read, so none of them may move the caller's cursor.
    @SuppressWarnings("rawtypes")
    @Test
    public void testImportFrom_AllStrategies_DoNotMoveDatasetCursor() throws SQLException {
        final Dataset dataset = threeRowDataset();
        dataset.moveToRow(1);

        assertEquals(1,
                DataTransferUtil.importFrom(dataset)
                        .columns(List.of("id", "name", "amount"))
                        .filter(row -> Long.valueOf(1L).equals(row[0]))
                        .to(ds, CSV_INSERT_SQL));
        assertEquals(1, dataset.currentRowIndex());

        assertEquals(1,
                DataTransferUtil.importFrom(dataset)
                        .columnTypes(Map.<String, Type> of("id", Type.of(Long.class)))
                        .filter(row -> Long.valueOf(2L).equals(row[0]))
                        .to(ds, CSV_INSERT_SQL));
        assertEquals(1, dataset.currentRowIndex());

        assertEquals(1, DataTransferUtil.importFrom(dataset).parameterSetter((q, row) -> {
            q.setLong(1, (Long) row[0]);
            q.setString(2, (String) row[1]);
            q.setDouble(3, (Double) row[2]);
        }).filter(row -> Long.valueOf(3L).equals(row[0])).to(ds, CSV_INSERT_SQL));
        assertEquals(1, dataset.currentRowIndex());

        assertEquals("Alice", nameOf(1));
        assertEquals("Bob", nameOf(2));
        assertEquals("Cara", nameOf(3));
    }

    // An unmapped column holding null is still bound as SQL NULL when a column-type map is supplied.
    @SuppressWarnings({ "rawtypes", "deprecation" })
    @Test
    public void testImportData_ColumnTypeMap_UnmappedNullValueBindsSqlNull() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name", "amount"), new Object[][] { { 1L, null, 10.5 } });

        try (Connection conn = ds.getConnection()) {
            assertEquals(1, DataTransferUtil.importData(dataset, conn, CSV_INSERT_SQL, Map.<String, Type> of("id", Type.of(Long.class))));
        }

        assertEquals(1, count("csv_tgt"));
        assertNull(nameOf(1));
    }

    // Configuring more than one value-mapping strategy is rejected when the import runs.
    @Test
    public void testImportFrom_MutuallyExclusiveStrategies_Throws() {
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(threeRowDataset())
                        .columns(List.of("id", "name", "amount"))
                        .parameterSetter((pq, row) -> pq.setLong(1, (Long) row[0]))
                        .to(ds, CSV_INSERT_SQL));
    }

    // The remaining mutually-exclusive strategy combinations (the test above covers columns+parameterSetter):
    // columns+columnTypes, columnTypes+parameterSetter, and all three configured at once are equally rejected.
    @SuppressWarnings("rawtypes")
    @Test
    public void testImportFrom_RemainingMutuallyExclusiveStrategyPairs_Throw() throws SQLException {
        final Map<String, Type> columnTypeMap = Map.of("id", Type.of(Long.class), "name", Type.of(String.class), "amount", Type.of(Double.class));

        // columns + columnTypes
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(threeRowDataset())
                        .columns(List.of("id", "name", "amount"))
                        .columnTypes(columnTypeMap)
                        .to(ds, CSV_INSERT_SQL));

        // columnTypes + parameterSetter
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(threeRowDataset())
                        .columnTypes(columnTypeMap)
                        .parameterSetter((pq, row) -> pq.setLong(1, (Long) row[0]))
                        .to(ds, CSV_INSERT_SQL));

        // all three strategies at once
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(threeRowDataset())
                        .columns(List.of("id", "name", "amount"))
                        .columnTypes(columnTypeMap)
                        .parameterSetter((pq, row) -> pq.setLong(1, (Long) row[0]))
                        .to(ds, CSV_INSERT_SQL));

        // The rejection happens before any row is imported.
        assertEquals(0, count("csv_tgt"));
    }

    private static final String COPY_SELECT_SQL = "SELECT id, name, amount FROM copy_src";
    private static final String COPY_INSERT_SQL = "INSERT INTO copy_tgt (id, name, amount) VALUES (?, ?, ?)";

    private String copyTgtName(final long id) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT name FROM copy_tgt WHERE id = ?")) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // copyFrom(DataSource, selectSql).fetchSize(..).batchSize(..).to(DataSource, insertSql)
    @Test
    public void testCopyFrom_DataSource_Sql() throws SQLException {
        final long copied = DataTransferUtil.copyFrom(ds, COPY_SELECT_SQL).fetchSize(1000).batchSize(2).to(ds, COPY_INSERT_SQL);

        assertEquals(3, copied);
        assertEquals(3, count("copy_tgt"));
    }

    // copyFrom(Connection, selectSql).parameterSetter(..).to(Connection, insertSql)
    @Test
    public void testCopyFrom_Connection_Sql_WithStmtSetter() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copyFrom(src, COPY_SELECT_SQL).batchSize(1).parameterSetter((pq, rs) -> {
                pq.setLong(1, rs.getLong(1));
                pq.setString(2, rs.getString(2).toUpperCase());
                pq.setDouble(3, rs.getDouble(3));
            }).to(tgt, COPY_INSERT_SQL);

            assertEquals(3, copied);
        }

        assertEquals(3, count("copy_tgt"));
        assertEquals("ALICE", copyTgtName(1));
    }

    // copyFrom(PreparedStatement).to(PreparedStatement)
    @Test
    public void testCopyFrom_Statement_To_Statement() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection();
             PreparedStatement sel = src.prepareStatement(COPY_SELECT_SQL);
             PreparedStatement ins = tgt.prepareStatement(COPY_INSERT_SQL)) {
            final long copied = DataTransferUtil.copyFrom(sel).batchSize(2).to(ins);

            assertEquals(3, copied);
        }

        assertEquals(3, count("copy_tgt"));
    }

    // copyTable(DataSource, table).to(DataSource, table) — schema-derived all-columns copy.
    @Test
    public void testCopyTable_DataSource_AllColumns() throws SQLException {
        final long copied = DataTransferUtil.copyTable(ds, "copy_src").to(ds, "copy_tgt");

        assertEquals(3, copied);
        assertEquals(3, count("copy_tgt"));
        assertEquals("Alice", copyTgtName(1));
    }

    // copyTable(Connection, table).columns(..).batchSize(..).to(Connection, table)
    @Test
    public void testCopyTable_Connection_SelectColumns() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copyTable(src, "copy_src").columns(List.of("id", "name")).batchSize(2).to(tgt, "copy_tgt");

            assertEquals(3, copied);
        }

        assertEquals(3, count("copy_tgt"));
        assertEquals("Alice", copyTgtName(1));
    }

    // ===== RowImportBuilder: importFrom / importCsvFrom (File / Reader / Iterator) =====

    private static final class Rec {
        final long id;
        final String name;
        final double amount;

        Rec(final long id, final String name, final double amount) {
            this.id = id;
            this.name = name;
            this.amount = amount;
        }
    }

    private List<Rec> threeRecs() {
        return List.of(new Rec(1, "Alice", 10.5), new Rec(2, "Bob", 20.0), new Rec(3, "Cara", 30.25));
    }

    // importFrom(Iterator).parameterSetter(..).to(DataSource, insertSql)
    @Test
    public void testImportFrom_Iterator_StmtSetter() throws SQLException {
        final long n = DataTransferUtil.importFrom(threeRecs().iterator()).parameterSetter((q, r) -> {
            q.setLong(1, r.id);
            q.setString(2, r.name);
            q.setDouble(3, r.amount);
        }).to(ds, CSV_INSERT_SQL);

        assertEquals(3, n);
        assertEquals(3, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
    }

    // importFrom(Iterator).filter(..).parameterSetter(..).to(Connection, insertSql)
    @Test
    public void testImportFrom_Iterator_StmtSetter_Filter() throws SQLException {
        try (Connection conn = ds.getConnection()) {
            final long n = DataTransferUtil.importFrom(threeRecs().iterator())
                    .filter(r -> r.id != 2) // skip Bob
                    .parameterSetter((q, r) -> {
                        q.setLong(1, r.id);
                        q.setString(2, r.name);
                        q.setDouble(3, r.amount);
                    })
                    .to(conn, CSV_INSERT_SQL);

            assertEquals(2, n);
        }

        assertEquals(2, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
        assertEquals("Cara", nameOf(3));
    }

    // importCsvFrom(Reader).parameterSetter(..).to(Connection, insertSql) — header line is skipped.
    @Test
    public void testImportCsvFrom_Reader_HeaderSkipped() throws SQLException {
        final java.io.Reader reader = new java.io.StringReader("id,name,amount\n1,Alice,10.5\n2,Bob,20.0\n3,Cara,30.25");

        try (Connection conn = ds.getConnection()) {
            final long n = DataTransferUtil.importCsvFrom(reader).parameterSetter((q, row) -> {
                q.setLong(1, Long.parseLong(row[0]));
                q.setString(2, row[1]);
                q.setDouble(3, Double.parseDouble(row[2]));
            }).to(conn, CSV_INSERT_SQL);

            assertEquals(3, n); // header skipped; 3 data rows
        }

        assertEquals(3, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
    }

    // importCsvFrom(File).filter(..).parameterSetter(..).to(DataSource, insertSql)
    @Test
    public void testImportCsvFrom_File_Filter() throws Exception {
        final File csv = File.createTempFile("rib_csv_", ".csv");
        csv.deleteOnExit();
        java.nio.file.Files.write(csv.toPath(), List.of("id,name,amount", "1,Alice,10.5", "2,Bob,20.0", "3,Cara,30.25"));

        final long n = DataTransferUtil.importCsvFrom(csv)
                .filter(row -> Double.parseDouble(row[2]) >= 20.0) // skip Alice
                .parameterSetter((q, row) -> {
                    q.setLong(1, Long.parseLong(row[0]));
                    q.setString(2, row[1]);
                    q.setDouble(3, Double.parseDouble(row[2]));
                })
                .to(ds, CSV_INSERT_SQL);

        assertEquals(2, n);
        assertEquals(2, count("csv_tgt"));
        assertEquals("Bob", nameOf(2));
    }

    // No value-binding strategy configured -> IllegalArgumentException at the terminal.
    @Test
    public void testRowImportBuilder_NoStrategy_Throws() {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(List.of("a", "b").iterator()).to(ds, CSV_INSERT_SQL));
    }

    // ===== CsvExportBuilder: exportCsv(DataSource / Connection / PreparedStatement / ResultSet) =====

    // exportCsv(DataSource, sql).to(Writer) — all columns.
    @Test
    public void testExportCsv_DataSource_ToWriter() throws SQLException {
        final java.io.StringWriter w = new java.io.StringWriter();

        final long n = DataTransferUtil.exportCsvFrom(ds, "SELECT id, name, amount FROM copy_src ORDER BY id").to(w);

        assertEquals(3, n);
        final String csv = w.toString();
        assertTrue(csv.contains("Alice"));
        assertTrue(csv.contains("Bob"));
        assertTrue(csv.contains("Cara"));
    }

    // exportCsv(Connection, sql).columns(..).to(Writer) — column selection drops the 'amount' column.
    @Test
    public void testExportCsv_Connection_SelectColumns_ToWriter() throws SQLException {
        final java.io.StringWriter w = new java.io.StringWriter();

        try (Connection conn = ds.getConnection()) {
            final long n = DataTransferUtil.exportCsvFrom(conn, "SELECT id AS \"id\", name AS \"name\", amount AS \"amount\" FROM copy_src ORDER BY id")
                    .columns(List.of("id", "name"))
                    .to(w);

            assertEquals(3, n);
        }

        final String csv = w.toString();
        assertTrue(csv.contains("id")); // id/name columns present in the header
        assertTrue(csv.contains("name"));
        assertTrue(csv.contains("Alice"));
        assertFalse(csv.contains("amount")); // 'amount' label excluded from the header
        assertFalse(csv.contains("10.5")); // 'amount' values excluded
        assertFalse(csv.contains("30.25"));
    }

    // exportCsvFrom(PreparedStatement).to(File) then importCsvFrom(File) round-trips back into csv_tgt.
    @Test
    public void testExportCsv_PreparedStatement_ToFile_RoundTrip() throws Exception {
        final File out = File.createTempFile("csv_export_", ".csv");
        out.deleteOnExit();

        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT id, name, amount FROM copy_src ORDER BY id")) {
            final long exported = DataTransferUtil.exportCsvFrom(st).to(out);
            assertEquals(3, exported);
        }

        assertTrue(out.length() > 0L);

        final long imported = DataTransferUtil.importCsvFrom(out).parameterSetter((q, row) -> {
            q.setLong(1, Long.parseLong(row[0]));
            q.setString(2, row[1]);
            q.setDouble(3, Double.parseDouble(row[2]));
        }).to(ds, CSV_INSERT_SQL);

        assertEquals(3, imported);
        assertEquals(3, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
    }

    // exportCsv(ResultSet).to(Writer) — a caller-supplied ResultSet is exported and left open.
    @Test
    public void testExportCsv_ResultSet_ToWriter() throws SQLException {
        final java.io.StringWriter w = new java.io.StringWriter();

        try (Connection conn = ds.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT id, name FROM copy_src ORDER BY id");
             ResultSet rs = st.executeQuery()) {
            final long n = DataTransferUtil.exportCsvFrom(rs).to(w);
            assertEquals(3, n);
        }

        assertTrue(w.toString().contains("Cara"));
    }

    // selectColumnNames naming a column absent from the result -> IllegalArgumentException.
    @Test
    public void testExportCsv_SelectColumns_UnknownColumn_Throws() {
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsvFrom(ds, "SELECT id, name FROM copy_src").columns(List.of("does_not_exist")).to(new java.io.StringWriter()));
    }

    // ===== Builder option setters not exercised elsewhere (batchIntervalInMillis / fetchSize / stmtSetter /
    // selectColumnNames / to(PreparedStatement)). Each test asserts real row counts and a sampled value. =====

    // DatasetImportBuilder.batchInterval(..) — the inter-batch pause setter (with batchSize=1 so a batch
    // boundary is crossed for every row).
    @Test
    public void testImportFrom_Dataset_BatchIntervalInMillis() throws SQLException {
        try (Connection conn = ds.getConnection()) {
            final int imported = DataTransferUtil.importFrom(threeRowDataset()).batchSize(1).batchInterval(Duration.ofMillis(1)).to(conn, CSV_INSERT_SQL);

            assertEquals(3, imported);
        }

        assertEquals(3, count("csv_tgt"));
        assertEquals("Alice", nameOf(1));
    }

    // RowImportBuilder.batchSize(..).batchInterval(..).parameterSetter(..).to(PreparedStatement) — covers the
    // batchSize/batchIntervalInMillis setters and the to(PreparedStatement) terminal that no other test reaches.
    @Test
    public void testImportFrom_Iterator_BatchSize_Interval_ToStatement() throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement stmt = conn.prepareStatement(CSV_INSERT_SQL)) {
            final long n = DataTransferUtil.importFrom(threeRecs().iterator()).batchSize(1).batchInterval(Duration.ofMillis(1)).parameterSetter((q, r) -> {
                q.setLong(1, r.id);
                q.setString(2, r.name);
                q.setDouble(3, r.amount);
            }).to(stmt);

            assertEquals(3, n);
        }

        assertEquals(3, count("csv_tgt"));
        assertEquals("Cara", nameOf(3));
    }

    // CopyFromDataSource.batchInterval(..).parameterSetter(..) — the pause setter plus the custom-binding setter
    // (the existing CopyFromDataSource test uses neither).
    @Test
    public void testCopyFrom_DataSource_BatchInterval_StmtSetter() throws SQLException {
        final long copied = DataTransferUtil.copyFrom(ds, COPY_SELECT_SQL).batchSize(1).batchInterval(Duration.ofMillis(1)).parameterSetter((pq, rs) -> {
            pq.setLong(1, rs.getLong(1));
            pq.setString(2, rs.getString(2).toUpperCase());
            pq.setDouble(3, rs.getDouble(3));
        }).to(ds, COPY_INSERT_SQL);

        assertEquals(3, copied);
        assertEquals(3, count("copy_tgt"));
        assertEquals("ALICE", copyTgtName(1));
    }

    // CopyFromConnection.fetchSize(..).batchInterval(..) — the fetchSize and pause setters, exercised with
    // the default (no stmtSetter) column-by-column copy.
    @Test
    public void testCopyFrom_Connection_FetchSize_BatchInterval() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection()) {
            final long copied = DataTransferUtil.copyFrom(src, COPY_SELECT_SQL)
                    .fetchSize(10)
                    .batchSize(2)
                    .batchInterval(Duration.ofMillis(1))
                    .to(tgt, COPY_INSERT_SQL);

            assertEquals(3, copied);
        }

        assertEquals(3, count("copy_tgt"));
        assertEquals("Alice", copyTgtName(1));
    }

    // CopyFromStatement.batchInterval(..).parameterSetter(..) — the pause setter plus the custom-binding setter
    // (the existing CopyFromStatement test uses neither).
    @Test
    public void testCopyFrom_Statement_BatchInterval_StmtSetter() throws SQLException {
        try (Connection src = ds.getConnection();
             Connection tgt = ds.getConnection();
             PreparedStatement sel = src.prepareStatement(COPY_SELECT_SQL);
             PreparedStatement ins = tgt.prepareStatement(COPY_INSERT_SQL)) {
            final long copied = DataTransferUtil.copyFrom(sel).batchSize(1).batchInterval(Duration.ofMillis(1)).parameterSetter((pq, rs) -> {
                pq.setLong(1, rs.getLong(1));
                pq.setString(2, rs.getString(2).toUpperCase());
                pq.setDouble(3, rs.getDouble(3));
            }).to(ins);

            assertEquals(3, copied);
        }

        assertEquals(3, count("copy_tgt"));
        assertEquals("BOB", copyTgtName(2));
    }

    // CopyTableFromDataSource.columns(..).batchSize(..) — the column-restriction and batchSize setters on the
    // DataSource table-copy builder (the existing DataSource table-copy test uses neither). 'amount' is dropped.
    @Test
    public void testCopyTable_DataSource_SelectColumns_BatchSize() throws SQLException {
        final long copied = DataTransferUtil.copyTable(ds, "copy_src").columns(List.of("id", "name")).batchSize(2).to(ds, "copy_tgt");

        assertEquals(3, copied);
        assertEquals(3, count("copy_tgt"));
        assertEquals("Alice", copyTgtName(1));
    }

    // newResultSetParameterSetter: the setter does not detect a closed query itself; binding through a query whose
    // statement was closed surfaces as the driver's SQLException (not IllegalStateException), as its Javadoc states.
    @Test
    public void testResultSetParameterSetter_ClosedQueryFailsWithSQLExceptionOnFirstBind() throws SQLException {
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil
                .newResultSetParameterSetter((rs, columnIndex) -> rs.getObject(columnIndex));

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, name, amount FROM copy_src WHERE id = 1")) {
            assertTrue(rs.next());

            final PreparedStatement insertStmt = conn.prepareStatement(COPY_INSERT_SQL);
            final PreparedQuery closedQuery = new PreparedQuery(insertStmt);
            closedQuery.close();
            assertTrue(insertStmt.isClosed());

            final Throwable failure = assertThrows(SQLException.class, () -> setter.accept(closedQuery, rs));
            assertFalse(failure instanceof IllegalStateException);
        }

        assertEquals(0, count("copy_tgt"));
    }

    // ===== Batch Failure, Pending-Batch Cleanup & Borrowed Statement Reusability =====

    @Test
    void setterValidationLeavesTheTargetReusableForEveryTransferSource() throws SQLException {
        final Dataset rows = Dataset.rows(List.of("id"), new Object[][] { { 1 }, { 2 } });
        final List<Throwables.Consumer<PreparedStatement, SQLException>> transfers = List
                .of(stmt -> DataTransferUtil.importFrom(rows).parameterSetter((query, row) -> {
                    if ((Integer) row[0] == 2) {
                        query.setParameters((Collection<?>) null);
                    }
                    query.setInt(1, (Integer) row[0]);
                }).to(stmt), stmt -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((query, id) -> {
                    if (id == 2) {
                        query.setTimestamp(1, LocalDateTime.MAX);
                    }
                    query.setInt(1, id);
                }).to(stmt), stmt -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n2\n")).parameterSetter((query, row) -> {
                    if ("2".equals(row[0])) {
                        query.setTimestamp(1, Instant.MAX);
                    }
                    query.setInt(1, Integer.parseInt(row[0]));
                }).to(stmt), stmt -> {
                    try (PreparedStatement source = stmt.getConnection().prepareStatement("VALUES (1), (2)")) {
                        DataTransferUtil.copyFrom(source).parameterSetter((query, row) -> {
                            if (row.getInt(1) == 2) {
                                query.setParameters((Collection<?>) null);
                            }
                            query.setInt(1, row.getInt(1));
                        }).to(stmt);
                    }
                });

        assertAll(transfers.stream().map(transfer -> () -> assertStatementReusableAfterFailure(IllegalArgumentException.class, transfer)));
    }

    @Test
    void transferClosesAnInternallyPreparedStatementOnceAfterBindingFailure() throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final String sql = "INSERT INTO transferred VALUES (?)";
        when(conn.prepareStatement(sql)).thenReturn(stmt);
        final SQLException cleanup = new SQLException("statement close failed");
        doThrow(cleanup).when(stmt).close();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(List.of(Instant.EPOCH, Instant.MAX).iterator())
                        .parameterSetter((query, instant) -> query.setTimestamp(1, instant))
                        .to(conn, sql));

        assertArrayEquals(new Throwable[] { cleanup }, failure.getSuppressed());
        verify(stmt).clearBatch();
        verify(stmt).close();
        verify(conn, never()).close();
    }

    @Test
    void transferClosesItsBindingQueryAndRestoresStatementSettingsOnSuccessAndFailure() throws SQLException {
        final AtomicInteger closed = new AtomicInteger();
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:");
             Statement setup = conn.createStatement()) {
            setup.execute("CREATE TABLE transferred (id INT)");
            try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO transferred VALUES (?)")) {
                stmt.setFetchSize(7);
                DataTransferUtil.importFrom(List.of(1).iterator()).parameterSetter((query, id) -> {
                    query.onClose(closed::incrementAndGet).setFetchSize(2).setInt(1, id);
                }).to(stmt);
                assertEquals(1, closed.get());
                assertEquals(7, stmt.getFetchSize());

                final IllegalStateException failure = new IllegalStateException("failed setter");
                assertSame(failure,
                        assertThrows(IllegalStateException.class, () -> DataTransferUtil.importFrom(List.of(2).iterator()).parameterSetter((query, id) -> {
                            query.onClose(() -> {
                                closed.incrementAndGet();
                                throw failure;
                            }).setFetchSize(3);
                            throw failure;
                        }).to(stmt)));
                assertEquals(2, closed.get());
                assertEquals(7, stmt.getFetchSize());
                assertFalse(stmt.isClosed());
            }
        }
    }

    @Test
    void failedDatasetFilterDiscardsQueuedRows() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("filter failed");
        final Dataset rows = Dataset.rows(List.of("id"), new Object[][] { { 1 }, { 2 } });

        assertStatementReusable(failure, stmt -> DataTransferUtil.importFrom(rows).filter(row -> {
            if ((Integer) row[0] == 2) {
                throw failure;
            }
            return true;
        }).to(stmt));
    }

    @Test
    void failedIteratorBindingDiscardsQueuedRows() throws SQLException {
        final SQLException failure = new SQLException("binding failed");

        assertStatementReusable(failure, stmt -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((query, id) -> {
            if (id == 2) {
                throw failure;
            }
            query.setInt(1, id);
        }).to(stmt));
    }

    @Test
    void failedCsvBindingDiscardsQueuedRows() throws SQLException {
        final SQLException failure = new SQLException("CSV binding failed");

        assertStatementReusable(failure, stmt -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n2\n")).parameterSetter((query, row) -> {
            if ("2".equals(row[0])) {
                throw failure;
            }
            query.setInt(1, Integer.parseInt(row[0]));
        }).to(stmt));
    }

    @Test
    void failedCopyDiscardsQueuedRows() throws SQLException {
        final SQLException failure = new SQLException("copy binding failed");

        assertStatementReusable(failure, stmt -> {
            try (PreparedStatement source = stmt.getConnection().prepareStatement("VALUES (1), (2)")) {
                try {
                    DataTransferUtil.copyFrom(source).parameterSetter((query, row) -> {
                        final int id = row.getInt(1);
                        if (id == 2) {
                            throw failure;
                        }
                        query.setInt(1, id);
                    }).to(stmt);
                } finally {
                    assertFalse(source.isClosed());
                }
            }
        });
    }

    @Test
    void copyBindingThatThrowsAnUndeclaredCheckedExceptionDiscardsQueuedRows() throws SQLException {
        final IOException failure = new IOException("undeclared checked binding failure");

        assertStatementReusable(failure, stmt -> {
            try (PreparedStatement source = stmt.getConnection().prepareStatement("VALUES (1), (2)")) {
                DataTransferUtil.copyFrom(source).parameterSetter((query, row) -> {
                    final int id = row.getInt(1);
                    if (id == 2) {
                        throw DataTransferUtilIntegrationTest.<RuntimeException> sneakyThrow(failure);
                    }
                    query.setInt(1, id);
                }).to(stmt);
            }
        });
    }

    @Test
    void undeclaredCheckedCleanupFailureIsSuppressedOnTheCopyFailure() throws SQLException {
        final PreparedStatement source = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("binding failed");
        final IOException cleanupFailure = new IOException("clear failed");
        when(source.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        doAnswer(invocation -> {
            throw cleanupFailure;
        }).when(stmt).clearBatch();

        final int[] calls = { 0 };
        final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(source).parameterSetter((query, row) -> {
            if (++calls[0] == 2) {
                throw failure;
            }
        }).to(stmt));

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[] { cleanupFailure }, thrown.getSuppressed());
        verify(stmt, never()).close();
    }

    @Test
    void failedCsvReadDiscardsQueuedRowsAndPreservesTheReadFailure() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final IOException failure = new IOException("CSV read failed");
        final Reader reader = new Reader() {
            private final String prefix = "id\n1\n";
            private int offset;

            @Override
            public int read(final char[] target, final int targetOffset, final int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                if (offset == prefix.length()) {
                    throw failure;
                }
                target[targetOffset] = prefix.charAt(offset++);
                return 1;
            }

            @Override
            public void close() {
                throw new AssertionError("The caller owns this reader");
            }
        };

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                () -> DataTransferUtil.importCsvFrom(reader).parameterSetter((query, row) -> query.setInt(1, Integer.parseInt(row[0]))).to(stmt));

        assertSame(failure, thrown.getCause());
        verify(stmt).addBatch();
        verify(stmt).clearBatch();
        verify(stmt, never()).close();
    }

    @Test
    void failedAddBatchDiscardsAPossiblyQueuedRow() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("addBatch failed");
        doThrow(failure).when(stmt).addBatch();

        assertSame(failure, assertThrows(SQLException.class,
                () -> DataTransferUtil.importFrom(List.of(1).iterator()).parameterSetter((query, id) -> query.setInt(1, id)).to(stmt)));

        verify(stmt).clearBatch();
        verify(stmt, never()).close();
    }

    @Test
    void fatalClearFailureStillClosesTheQueryWithoutClosingTheBorrowedStatement() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException binding = new SQLException("binding failed");
        final InternalError fatal = new InternalError("clear failed");
        final AtomicInteger closed = new AtomicInteger();
        doThrow(fatal).when(stmt).clearBatch();

        assertSame(fatal, assertThrows(InternalError.class, () -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((query, id) -> {
            if (id == 2) {
                throw binding;
            }
            query.onClose(closed::incrementAndGet);
        }).to(stmt)));
        assertArrayEquals(new Throwable[] { binding }, fatal.getSuppressed());
        assertEquals(1, closed.get());
        verify(stmt, never()).close();
    }

    @Test
    void cleanupFailureIsSuppressedOnTheTransferFailure() throws SQLException {
        for (final Throwable cleanupFailure : new Throwable[] { new SQLException("clear failed"), new IllegalStateException("clear failed"),
                new AssertionError("clear failed") }) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException failure = new SQLException("binding failed");
            doThrow(cleanupFailure).when(stmt).clearBatch();

            final SQLException thrown = assertThrows(SQLException.class,
                    () -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((query, id) -> {
                        if (id == 2) {
                            throw failure;
                        }
                    }).to(stmt));

            assertSame(failure, thrown);
            assertArrayEquals(new Throwable[] { cleanupFailure }, thrown.getSuppressed());
            verify(stmt, never()).close();
        }
    }

    @Test
    void failedIteratorReadDiscardsQueuedRows() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("iterator failed");
        final Iterator<Integer> rows = new Iterator<>() {
            private boolean consumed;

            @Override
            public boolean hasNext() {
                if (consumed) {
                    throw failure;
                }
                return true;
            }

            @Override
            public Integer next() {
                consumed = true;
                return 1;
            }
        };

        assertStatementReusable(failure, stmt -> DataTransferUtil.importFrom(rows).parameterSetter((query, id) -> query.setInt(1, id)).to(stmt));
    }

    @Test
    void failedCopyReadDiscardsQueuedRowsAndClosesOnlyItsResultSet() throws SQLException {
        final PreparedStatement source = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("source read failed");
        when(source.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getInt(1)).thenReturn(1);

        assertStatementReusable(failure, stmt -> DataTransferUtil.copyFrom(source).parameterSetter((query, row) -> query.setInt(1, row.getInt(1))).to(stmt));

        verify(rows).close();
        verify(source, never()).close();
    }

    @Test
    void failedCsvParsingDiscardsQueuedRows() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n2,3\n"))
                        .parameterSetter((query, row) -> query.setInt(1, Integer.parseInt(row[0])))
                        .to(stmt));

        verify(stmt).addBatch();
        verify(stmt).clearBatch();
        verify(stmt, never()).close();
    }

    // A Kotlin (or sneaky-throwing) callback can throw a checked exception that its functional interface does not declare.
    @Test
    void undeclaredCheckedCallbackFailureDiscardsQueuedRows() throws SQLException {
        final Exception failure = new Exception("undeclared checked failure");

        final List<Throwables.Consumer<PreparedStatement, SQLException>> transfers = List
                .of(stmt -> DataTransferUtil.importFrom(Dataset.rows(List.of("id"), new Object[][] { { 1 }, { 2 } })).parameterSetter((query, row) -> {
                    if ((Integer) row[0] == 2) {
                        sneakyThrow(failure);
                    }
                    query.setInt(1, (Integer) row[0]);
                }).to(stmt), stmt -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((query, id) -> {
                    if (id == 2) {
                        sneakyThrow(failure);
                    }
                    query.setInt(1, id);
                }).to(stmt), stmt -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).filter(id -> {
                    if (id == 2) {
                        sneakyThrow(failure);
                    }
                    return true;
                }).parameterSetter((query, id) -> query.setInt(1, id)).to(stmt),
                        stmt -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n2\n")).parameterSetter((query, row) -> {
                            if ("2".equals(row[0])) {
                                sneakyThrow(failure);
                            }
                            query.setInt(1, Integer.parseInt(row[0]));
                        }).to(stmt));

        assertAll(transfers.stream().map(transfer -> () -> assertStatementReusable(failure, transfer)));
    }

    @Test
    void failureAfterCompletedBatchesOnlyDiscardsTheUnexecutedRows() throws SQLException {
        final SQLException failure = new SQLException("fourth row failed");
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:");
             Statement setup = conn.createStatement()) {
            setup.execute("CREATE TABLE transferred (id INT)");
            try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO transferred VALUES (?)")) {
                assertSame(failure, assertThrows(SQLException.class,
                        () -> DataTransferUtil.importFrom(List.of(1, 2, 3, 4).iterator()).batchSize(2).parameterSetter((query, id) -> {
                            if (id == 4) {
                                throw failure;
                            }
                            query.setInt(1, id);
                        }).to(stmt)));

                assertFalse(stmt.isClosed());
                assertArrayEquals(new int[0], stmt.executeBatch());
            }
            try (ResultSet rows = setup.executeQuery("SELECT id FROM transferred ORDER BY id")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void failureImmediatelyAfterACompletedBatchDoesNotClearAgain() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError failure = new AssertionError("next binding failed");
        when(stmt.executeBatch()).thenReturn(new int[] { 1 });

        assertSame(failure,
                assertThrows(AssertionError.class, () -> DataTransferUtil.importFrom(List.of(1, 2).iterator()).batchSize(1).parameterSetter((query, id) -> {
                    if (id == 2) {
                        throw failure;
                    }
                    query.setInt(1, id);
                }).to(stmt)));

        verify(stmt).executeBatch();
        verify(stmt).clearBatch();
        verify(stmt, never()).close();
    }

    @Test
    void failedExecutionRetriesFailedCleanupWithoutLosingTheOriginalFailure() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("execution failed");
        final SQLException cleanupFailure = new SQLException("first cleanup failed");
        doThrow(failure).when(stmt).executeBatch();
        doThrow(cleanupFailure).doNothing().when(stmt).clearBatch();

        assertSame(failure, assertThrows(SQLException.class,
                () -> DataTransferUtil.importFrom(List.of(1).iterator()).parameterSetter((query, id) -> query.setInt(1, id)).to(stmt)));

        assertArrayEquals(new Throwable[] { cleanupFailure }, failure.getSuppressed());
        verify(stmt, times(2)).clearBatch();
        verify(stmt, never()).close();
    }

    @Test
    void sharedCleanupFailureIsNotSelfSuppressed() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("shared failure");
        doThrow(failure).when(stmt).addBatch();
        doThrow(failure).when(stmt).clearBatch();

        assertSame(failure, assertThrows(SQLException.class,
                () -> DataTransferUtil.importFrom(List.of(1).iterator()).parameterSetter((query, id) -> query.setInt(1, id)).to(stmt)));

        assertEquals(0, failure.getSuppressed().length);
        verify(stmt, never()).close();
    }

    @Test
    void failureBeforeAddingRowsDoesNotClearACallersExistingBatch() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("first binding failed");

        assertSame(failure, assertThrows(SQLException.class, () -> DataTransferUtil.importFrom(List.of(1).iterator()).parameterSetter((query, id) -> {
            throw failure;
        }).to(stmt)));

        verify(stmt, never()).addBatch();
        verify(stmt, never()).clearBatch();
        verify(stmt, never()).close();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrow(final Throwable failure) throws E {
        throw (E) failure;
    }

    private static void assertStatementReusable(final Throwable failure, final Throwables.Consumer<PreparedStatement, SQLException> transfer)
            throws SQLException {
        assertSame(failure, assertStatementReusableAfterFailure(failure.getClass(), transfer));
    }

    private static Throwable assertStatementReusableAfterFailure(final Class<? extends Throwable> failureType,
            final Throwables.Consumer<PreparedStatement, SQLException> transfer) throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:");
             Statement setup = conn.createStatement()) {
            setup.execute("CREATE TABLE transferred (id INT)");

            final Throwable failure;
            try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO transferred VALUES (?)")) {
                failure = assertThrows(failureType, () -> transfer.accept(stmt));
                assertFalse(stmt.isClosed());
                assertArrayEquals(new int[0], stmt.executeBatch(), "A failed transfer must not leave rows queued on the caller's statement");

                stmt.setInt(1, 3);
                stmt.addBatch();
                assertArrayEquals(new int[] { 1 }, stmt.executeBatch());
            }

            try (ResultSet rows = setup.executeQuery("SELECT id FROM transferred")) {
                assertTrue(rows.next());
                assertEquals(3, rows.getInt(1));
                assertFalse(rows.next());
            }
            return failure;
        }
    }
}
