package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

@Tag("integration")
@Tag("2025")
public class DataTransferCopyIntegrationTest extends TestBase {

    @Test
    void copyingAllColumnsRejectsReservedNamesBeforeWritingAnyRows() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_review_source", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_review_target", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE source_values (id INT, \"ORDER\" VARCHAR(80), \"USER\" VARCHAR(80))");
            targetStmt.execute("CREATE TABLE target_values (\"USER\" VARCHAR(80), id INT, \"ORDER\" VARCHAR(80))");
            sourceStmt.execute("INSERT INTO source_values VALUES (1, 'first order', 'stored user')");

            assertUnquotable("ORDER", () -> DataTransferUtil.copy(source, target, "source_values", "target_values"));
            assertEmpty(targetStmt, "target_values");
        }
    }

    @Test
    void tableCopiesRejectBareExpressionColumnsButExplicitSqlPreservesTheirValues() throws Exception {
        for (final String name : List.of("ROWNUM", "CURRENT_PATH", "UNKNOWN", "_ROWID_")) {
            try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_expression_source_" + name, "sa", "");
                 Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_expression_target_" + name, "sa", "");
                 Statement sourceStmt = source.createStatement();
                 Statement targetStmt = target.createStatement()) {
                sourceStmt.execute("CREATE TABLE source_values (id INT, \"" + name + "\" VARCHAR(80))");
                targetStmt.execute("CREATE TABLE target_values (id INT, \"" + name + "\" VARCHAR(80))");
                sourceStmt.execute("INSERT INTO source_values VALUES (1, 'stored payload')");

                assertUnquotable(name, () -> DataTransferUtil.copy(source, target, "source_values", "target_values"));
                assertEmpty(targetStmt, "target_values");
                assertUnquotable(name, () -> DataTransferUtil.copy(source, target, "source_values", "target_values", List.of("id", name)));
                assertEmpty(targetStmt, "target_values");

                assertEquals(1, DataTransferUtil.copy(source, "SELECT id, \"" + name + "\" FROM source_values", target,
                        "INSERT INTO target_values(id, \"" + name + "\") VALUES (?, ?)"));
                try (ResultSet rows = targetStmt.executeQuery("SELECT id, \"" + name + "\" FROM target_values")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1));
                    assertEquals("stored payload", rows.getString(2));
                    assertFalse(rows.next());
                }
            }
        }
    }

    @Test
    void copyingOrdinaryColumnsPreservesValuesAcrossCaseFoldingAndDifferentColumnOrders() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_review_upper", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_review_lower;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE source_values (id INT, note VARCHAR(80), details VARCHAR(80))");
            targetStmt.execute("CREATE TABLE target_values (note VARCHAR(80), details VARCHAR(80), id INT)");
            sourceStmt.execute("INSERT INTO source_values VALUES (1, 'first note', 'first details'), (2, 'second note', 'second details')");

            assertEquals(2, DataTransferUtil.copy(source, target, "source_values", "target_values"));

            try (ResultSet rows = targetStmt.executeQuery("SELECT id, note, details FROM target_values ORDER BY id")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals("first note", rows.getString(2));
                assertEquals("first details", rows.getString(3));
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
                assertEquals("second note", rows.getString(2));
                assertEquals("second details", rows.getString(3));
                assertFalse(rows.next());
            }
        }
    }

    // The default copy setter on a second real driver: typed values, a LOB, and a row of untyped SQL NULLs in both directions.
    @Test
    void tableCopy_betweenHsqldbAndH2_preservesTypedValuesAndNullsInBothDirections() throws Exception {
        final String columns = "(id INT, name VARCHAR(20), ts TIMESTAMP, d DATE, bin VARBINARY(10), amount DECIMAL(10,2), flag BOOLEAN, big BIGINT, c CLOB)";

        try (Connection hsql = DriverManager.getConnection("jdbc:hsqldb:mem:transfer_copy_" + System.nanoTime() + ";shutdown=true", "SA", "");
             Connection h2 = DriverManager.getConnection("jdbc:h2:mem:transfer_copy_" + System.nanoTime(), "sa", "");
             Statement hsqlStmt = hsql.createStatement();
             Statement h2Stmt = h2.createStatement()) {
            hsqlStmt.execute("CREATE TABLE source_rows " + columns);
            hsqlStmt.execute("CREATE TABLE returned_rows " + columns);
            h2Stmt.execute("CREATE TABLE copied_rows " + columns);
            hsqlStmt.execute("INSERT INTO source_rows VALUES (1, 'a', TIMESTAMP '2020-01-02 03:04:05', DATE '2020-01-02', X'0102', 1.50, TRUE, "
                    + "9000000000, 'clob text')");
            hsqlStmt.execute("INSERT INTO source_rows VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)");

            assertEquals(2, DataTransferUtil.copyTable(hsql, "source_rows").batchSize(1).to(h2, "copied_rows"));
            assertEquals(2, DataTransferUtil.copy(h2, hsql, "copied_rows", "returned_rows"));

            final List<String> expected = List.of("1|a|2020-01-02 03:04:05.0|2020-01-02|[1, 2]|1.50|true|9000000000|clob text",
                    "2|null|null|null|null|null|null|null|null");
            assertEquals(expected, readTypedRows(h2Stmt, "copied_rows"));
            assertEquals(expected, readTypedRows(hsqlStmt, "returned_rows"));
        }
    }

    // H2 returns an Interval object and, for a ROW, a result set. Bound as the JSON of a bean, neither could be inserted.
    @Test
    void defaultCopySetterHandsDriverObjectsBackUnchanged() throws Exception {
        final String columns = "(id INT, elapsed INTERVAL DAY TO SECOND, pair ROW(x INT, y VARCHAR))";

        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_driver_objects_source", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_driver_objects_target", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE source_rows " + columns);
            targetStmt.execute("CREATE TABLE copied_rows " + columns);
            sourceStmt.execute("INSERT INTO source_rows VALUES (1, INTERVAL '1 2:3:4.5' DAY TO SECOND, ROW(1, 'b')), (2, NULL, NULL)");

            assertEquals(2, DataTransferUtil.copyTable(source, "source_rows").to(target, "copied_rows"));
            assertEquals(2, DataTransferUtil.copyFrom(source, "SELECT id + 2, elapsed, pair FROM source_rows")
                    .to(target, "INSERT INTO copied_rows VALUES (?, ?, ?)"));

            try (ResultSet rows = targetStmt.executeQuery("SELECT id, elapsed, pair FROM copied_rows ORDER BY id")) {
                for (int id = 1; id <= 4; id++) {
                    assertTrue(rows.next());
                    assertEquals(id, rows.getInt(1));
                    assertEquals(id % 2 == 0 ? null : "INTERVAL '1 02:03:04.5' DAY TO SECOND", rows.getString(2));
                    assertEquals(id % 2 == 0 ? null : "ROW (1, b)", rows.getString(3));
                }
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void copyingAllColumnsRejectsExactStoredCaseInsteadOfReadingTheFoldedColumn() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_review_exact_source", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_review_exact_target", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE source_values (id INT, mixedcase VARCHAR(80), \"MixedCase\" VARCHAR(80))");
            targetStmt.execute("CREATE TABLE target_values (\"MixedCase\" VARCHAR(80), id INT, mixedcase VARCHAR(80))");
            sourceStmt.execute("INSERT INTO source_values VALUES (1, 'ordinary column', 'exact column')");

            assertUnquotable("MixedCase", () -> DataTransferUtil.copy(source, target, "source_values", "target_values"));
            assertEmpty(targetStmt, "target_values");
        }
    }

    @Test
    void tableCopyRejectsExplicitlyDelimitedTableAndSelectedColumnNames() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_review_explicit_source", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_review_explicit_target", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE source_values (id INT, note VARCHAR(80))");
            targetStmt.execute("CREATE TABLE target_values (id INT, note VARCHAR(80))");
            sourceStmt.execute("INSERT INTO source_values VALUES (1, 'payload')");

            assertUnquotable("SOURCE_VALUES", () -> DataTransferUtil.copy(source, target, "\"SOURCE_VALUES\"", "target_values"));
            assertUnquotable("TARGET_VALUES", () -> DataTransferUtil.copy(source, target, "source_values", "PUBLIC.\"TARGET_VALUES\""));
            for (final String column : List.of("\"ID\"", "`ID`", "[ID]")) {
                assertUnquotable("ID", () -> DataTransferUtil.copy(source, target, "source_values", "target_values", List.of(column, "note")));
            }
            assertEmpty(targetStmt, "target_values");
        }
    }

    @Test
    void explicitSqlCopyPreservesCallerControlledQuoting() throws Exception {
        try (Connection source = DriverManager.getConnection("jdbc:h2:mem:transfer_review_raw_source", "sa", "");
             Connection target = DriverManager.getConnection("jdbc:h2:mem:transfer_review_raw_target", "sa", "");
             Statement sourceStmt = source.createStatement();
             Statement targetStmt = target.createStatement()) {
            sourceStmt.execute("CREATE TABLE \"source values\" (id INT, \"ORDER\" VARCHAR(80), \"USER\" VARCHAR(80), \"MixedCase\" VARCHAR(80))");
            targetStmt.execute("CREATE TABLE \"target values\" (\"MixedCase\" VARCHAR(80), \"USER\" VARCHAR(80), id INT, \"ORDER\" VARCHAR(80))");
            sourceStmt.execute("INSERT INTO \"source values\" VALUES (1, 'first order', 'stored user', 'exact value')");

            assertEquals(1, DataTransferUtil.copy(source, "SELECT id, \"ORDER\", \"USER\", \"MixedCase\" FROM \"source values\"", target,
                    "INSERT INTO \"target values\"(id, \"ORDER\", \"USER\", \"MixedCase\") VALUES (?, ?, ?, ?)"));
            try (ResultSet rows = targetStmt.executeQuery("SELECT id, \"ORDER\", \"USER\", \"MixedCase\" FROM \"target values\"")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals("first order", rows.getString(2));
                assertEquals("stored user", rows.getString(3));
                assertEquals("exact value", rows.getString(4));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void testCopy_AlignsInsertColumnOrderToSourceForAllColumnOverloads() throws Exception {
        // Two in-memory H2 datasources with the same table but different column declaration orders.
        final DataSource srcDs = JdbcUtil.createHikariDataSource("jdbc:h2:mem:copy_src_order;DB_CLOSE_DELAY=-1", "sa", "");
        final DataSource tgtDs = JdbcUtil.createHikariDataSource("jdbc:h2:mem:copy_tgt_order;DB_CLOSE_DELAY=-1", "sa", "");

        try {
            try (Connection conn = srcDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE T_ORDER (a INT, b INT, c INT)");
                st.execute("INSERT INTO T_ORDER (a, b, c) VALUES (10, 20, 30)");
            }
            // Target has the SAME columns in REVERSE order: c, b, a
            try (Connection conn = tgtDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE T_ORDER (c INT, b INT, a INT)");
            }

            // Exercise the direct all-column overload and the selected-column overload's documented
            // null/empty aliases. All three must derive one shared order from the source metadata.
            for (int mode = 0; mode < 3; mode++) {
                try (Connection conn = tgtDs.getConnection();
                     Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM T_ORDER");
                }

                try (Connection srcConn = srcDs.getConnection();
                     Connection tgtConn = tgtDs.getConnection()) {
                    final long copied = mode == 0 ? DataTransferUtil.copy(srcConn, tgtConn, "T_ORDER", "T_ORDER", 10)
                            : DataTransferUtil.copy(srcConn, tgtConn, "T_ORDER", "T_ORDER", mode == 1 ? null : List.of(), 10);
                    assertEquals(1L, copied);
                }

                // The target row must hold (a=10, b=20, c=30) matching the source.
                try (Connection conn = tgtDs.getConnection();
                     Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT a, b, c FROM T_ORDER")) {
                    assertTrue(rs.next());
                    assertEquals(10, rs.getInt("a"), "column 'a' must hold the source value 10, not the swapped 30");
                    assertEquals(20, rs.getInt("b"));
                    assertEquals(30, rs.getInt("c"), "column 'c' must hold the source value 30, not the swapped 10");
                }
            }
        } finally {
            ((com.zaxxer.hikari.HikariDataSource) srcDs).close();
            ((com.zaxxer.hikari.HikariDataSource) tgtDs).close();
        }
    }

    @Test
    void tableCopyBorrowsEachConnectionOnceForMetadataAndRows() throws Exception {
        for (final boolean selectedColumns : List.of(false, true)) {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:copy_source_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource target = new JdbcDataSource();
            target.setURL("jdbc:h2:mem:copy_target_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE source_rows (id INT, note VARCHAR(20))");
                statement.execute("INSERT INTO source_rows VALUES (1, 'one'), (2, 'two')");
            }
            try (Connection connection = target.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE target_rows (note VARCHAR(20), id INT)");
            }

            final JdbcDataSource countingSource = spy(source);
            final JdbcDataSource countingTarget = spy(target);
            final DataTransferUtil.CopyTableFromDataSource copy = DataTransferUtil.copyTable(countingSource, "source_rows");
            if (selectedColumns) {
                copy.columns(List.of("id", "note"));
            }
            assertEquals(2, copy.to(countingTarget, "target_rows"));
            verify(countingSource).getConnection();
            verify(countingTarget).getConnection();

            try (Connection connection = target.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT id, note FROM target_rows ORDER BY id")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals("one", rows.getString(2));
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
                assertEquals("two", rows.getString(2));
                assertFalse(rows.next());
            }
        }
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

    @Test
    void sameConnectionTableCopyReadsUnquotedIdentifierCaseOnce() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:same_conn_table_copy;DB_CLOSE_DELAY=-1")) {
            final Connection spyConn = spy(conn);
            final DatabaseMetaData spyMeta = spy(conn.getMetaData());
            when(spyConn.getMetaData()).thenReturn(spyMeta);

            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS same_conn_copy_src");
                st.execute("DROP TABLE IF EXISTS same_conn_copy_dst");
                st.execute("CREATE TABLE same_conn_copy_src (ID INT, NAME VARCHAR(20))");
                st.execute("CREATE TABLE same_conn_copy_dst (ID INT, NAME VARCHAR(20))");
                st.execute("INSERT INTO same_conn_copy_src VALUES (1, 'a')");
            }

            assertEquals(1, DataTransferUtil.copy(spyConn, spyConn, "same_conn_copy_src", "same_conn_copy_dst"));
            verify(spyMeta, times(1)).storesUpperCaseIdentifiers();
        }
    }

    private static void assertUnquotable(final String identifier, final org.junit.jupiter.api.function.Executable call) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, call);
        assertTrue(failure.getMessage().contains(identifier), failure.getMessage());
    }

    private static List<String> readTypedRows(final Statement stmt, final String tableName) throws SQLException {
        final List<String> result = new ArrayList<>();

        try (ResultSet rows = stmt.executeQuery("SELECT id, name, ts, d, bin, amount, flag, big, c FROM " + tableName + " ORDER BY id")) {
            while (rows.next()) {
                final byte[] bin = rows.getBytes(5);
                result.add(rows.getInt(1) + "|" + rows.getString(2) + "|" + rows.getTimestamp(3) + "|" + rows.getDate(4) + "|"
                        + (bin == null ? null : java.util.Arrays.toString(bin)) + "|" + rows.getBigDecimal(6) + "|" + rows.getObject(7) + "|"
                        + rows.getObject(8) + "|" + rows.getString(9));
            }
        }

        return result;
    }

    private static void assertEmpty(final Statement stmt, final String tableName) throws SQLException {
        try (ResultSet rows = stmt.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
    }
}
