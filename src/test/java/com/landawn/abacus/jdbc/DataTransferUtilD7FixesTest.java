package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Throwables;

class DataTransferUtilD7FixesTest extends TestBase {

    // F131
    @Test
    void postgresBacktickOperatorDoesNotCorruptTrailingSemicolonStripping() throws SQLException {
        final List<String> preparedSql = new ArrayList<>();
        final SQLException stop = new SQLException("stop after prepare");
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(inv -> {
            preparedSql.add(inv.getArgument(0));
            throw stop;
        });

        final String queryWithTrailing = "SELECT a ` b FROM t;";
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, queryWithTrailing, new StringWriter())));

        final String queryWithLiteralSemicolon = "SELECT a ` b FROM t WHERE z = 'p`q' AND w = '; -- x'";
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, queryWithLiteralSemicolon, new StringWriter())));

        assertEquals(List.of("SELECT a ` b FROM t", queryWithLiteralSemicolon), preparedSql);
    }

    // F132
    @Test
    void resolveImportColumnTypesHandlesResizingMapAndNullColumnNames() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "Alice" } });
        final PreparedStatement stmt = mock(PreparedStatement.class);

        final Map<String, Type<?>> growingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return new AbstractSet<>() {
                    @Override
                    public Iterator<Entry<String, Type<?>>> iterator() {
                        return List.<Entry<String, Type<?>>> of(Map.entry("id", Type.of(Integer.class)), Map.entry("unknown_col", Type.of(String.class)))
                                .iterator();
                    }

                    @Override
                    public int size() {
                        return 1;
                    }
                };
            }
        };
        final IllegalArgumentException growingError = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(dataset, stmt, growingMap));
        assertTrue(growingError.getMessage().contains("unknown_col"), growingError.getMessage());

        final Map<String, Type<?>> shrinkingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Collections.emptySet();
            }
        };
        assertEquals(1, DataTransferUtil.importData(dataset, stmt, shrinkingMap));

        final Dataset nullColumnDataset = spy(Dataset.rows(List.of("col1", "name"), new Object[0][]));
        when(nullColumnDataset.columnNames()).thenReturn(ImmutableList.wrap(Arrays.asList(null, "name")));
        final Map<String, Type<?>> singleNullKey = Collections.singletonMap(null, Type.of(String.class));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(nullColumnDataset, stmt, singleNullKey));

        final Map<String, Type<?>> twoEntryNullKey = new java.util.LinkedHashMap<>();
        twoEntryNullKey.put(null, Type.of(String.class));
        twoEntryNullKey.put("name", Type.of(String.class));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(nullColumnDataset, stmt, twoEntryNullKey));
    }

    // F133
    @Test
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

    // F134
    @Test
    void importDatasetRowsHandlesHeterogeneousRuntimeTypesPerSlotWithAndWithoutRepeats() throws Exception {
        final InputStream streamValue = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
        final Dataset dataset = Dataset.rows(List.of("v", "tag"), new Object[][] { { 10, "a" }, { "hello", 20L }, { null, "b" }, { streamValue, null } });

        final PreparedStatement stmtNoRepeat = mock(PreparedStatement.class);
        assertEquals(4, DataTransferUtil.importData(dataset, stmtNoRepeat));
        verify(stmtNoRepeat).setInt(1, 10);
        verify(stmtNoRepeat).setString(2, "a");
        verify(stmtNoRepeat).setString(1, "hello");
        verify(stmtNoRepeat).setLong(2, 20L);
        verify(stmtNoRepeat).setObject(1, null);
        verify(stmtNoRepeat).setString(2, "b");
        verify(stmtNoRepeat).setBinaryStream(1, streamValue);
        verify(stmtNoRepeat).setObject(2, null);

        final InputStream streamForRepeat = new ByteArrayInputStream("xyz".getBytes(StandardCharsets.UTF_8));
        final Dataset repeatDataset = Dataset.rows(List.of("v"), new Object[][] { { 7 }, { "s" }, { null }, { streamForRepeat } });
        final PreparedStatement stmtRepeat = mock(PreparedStatement.class);
        when(stmtRepeat.isClosed()).thenReturn(false);
        assertEquals(4, DataTransferUtil.importData(repeatDataset, List.of("v", "v"), stmtRepeat));
        verify(stmtRepeat).setInt(1, 7);
        verify(stmtRepeat).setInt(2, 7);
        verify(stmtRepeat).setString(1, "s");
        verify(stmtRepeat).setString(2, "s");
        verify(stmtRepeat).setObject(1, null);
        verify(stmtRepeat).setObject(2, null);
        final ArgumentCaptor<InputStream> s1 = ArgumentCaptor.forClass(InputStream.class);
        final ArgumentCaptor<InputStream> s2 = ArgumentCaptor.forClass(InputStream.class);
        verify(stmtRepeat).setBinaryStream(org.mockito.ArgumentMatchers.eq(1), s1.capture());
        verify(stmtRepeat).setBinaryStream(org.mockito.ArgumentMatchers.eq(2), s2.capture());
        assertEquals("xyz", new String(s1.getValue().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals("xyz", new String(s2.getValue().readAllBytes(), StandardCharsets.UTF_8));
    }

    // F135 & F141
    @Test
    void nullDatabaseMetaDataThrowsUncheckedSqlExceptionAndSemicolonExportReadsProductOnce() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Connection noMetaConn = mock(Connection.class);
        when(noMetaConn.getMetaData()).thenReturn(null);
        when(noMetaConn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        when(noMetaConn.prepareStatement(anyString())).thenReturn(stmt);

        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(noMetaConn, "SELECT 1", new StringWriter()));

        final Connection targetConn = mock(Connection.class);
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(noMetaConn, "SELECT 1", targetConn, "INSERT INTO t VALUES (?)"));

        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsmd = mock(ResultSetMetaData.class);
        when(stmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsmd);
        when(probeRsmd.getColumnCount()).thenReturn(1);
        when(probeRsmd.getColumnLabel(1)).thenReturn("id");
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(noMetaConn, targetConn, "src", "dst"));

        // Export with ';' queries conn.getMetaData() and getDatabaseProductName() only once.
        final Connection h2Conn = mock(Connection.class);
        final DatabaseMetaData h2Meta = mock(DatabaseMetaData.class);
        final PreparedStatement exportStmt = mock(PreparedStatement.class);
        final SQLException stop = new SQLException("stop after fetch");
        when(h2Conn.getMetaData()).thenReturn(h2Meta);
        when(h2Meta.getDatabaseProductName()).thenReturn("H2");
        when(h2Meta.getDatabaseProductVersion()).thenReturn("2.0");
        when(h2Conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(exportStmt);
        when(exportStmt.executeQuery()).thenThrow(stop);

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(h2Conn, "SELECT 1;", new StringWriter())));
        verify(h2Conn, times(1)).getMetaData();
        verify(h2Meta, times(1)).getDatabaseProductName();
    }

    // F136
    @Test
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

    // F139
    @Test
    void nullResultSetFromExecuteQueryThrowsSqlException(@TempDir final Path tempDir) throws SQLException {
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        when(selectStmt.executeQuery()).thenReturn(null);

        assertThrows(SQLException.class, () -> DataTransferUtil.copy(selectStmt, insertStmt, 10, 0, (q, rs) -> {
        }));
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(selectStmt, tempDir.resolve("out.csv").toFile()));
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(selectStmt).to(new StringWriter()));

        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.0");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(selectStmt);
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, "SELECT 1", new StringWriter()));
    }

    // F140
    @Test
    void tableCopyProbeDistinguishesNullResultSetAndNullMetadataFromZeroColumns() throws SQLException {
        final Connection targetConn = mock(Connection.class);

        final Connection nullRsConn = mock(Connection.class);
        final PreparedStatement nullRsStmt = mock(PreparedStatement.class);
        when(nullRsConn.prepareStatement(anyString())).thenReturn(nullRsStmt);
        when(nullRsStmt.executeQuery()).thenReturn(null);
        final UncheckedSQLException nullRsError = assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(nullRsConn, targetConn, "src", "dst"));
        assertInstanceOf(SQLException.class, nullRsError.getCause());

        final Connection nullMetaConn = mock(Connection.class);
        final PreparedStatement nullMetaStmt = mock(PreparedStatement.class);
        final ResultSet nullMetaRs = mock(ResultSet.class);
        when(nullMetaConn.prepareStatement(anyString())).thenReturn(nullMetaStmt);
        when(nullMetaStmt.executeQuery()).thenReturn(nullMetaRs);
        when(nullMetaRs.getMetaData()).thenReturn(null);
        final UncheckedSQLException nullMetaError = assertThrows(UncheckedSQLException.class,
                () -> DataTransferUtil.copy(nullMetaConn, targetConn, "src", "dst"));
        assertInstanceOf(SQLException.class, nullMetaError.getCause());

        final Connection zeroColConn = mock(Connection.class);
        final PreparedStatement zeroColStmt = mock(PreparedStatement.class);
        final ResultSet zeroColRs = mock(ResultSet.class);
        final ResultSetMetaData zeroColMeta = mock(ResultSetMetaData.class);
        when(zeroColConn.prepareStatement(anyString())).thenReturn(zeroColStmt);
        when(zeroColStmt.executeQuery()).thenReturn(zeroColRs);
        when(zeroColRs.getMetaData()).thenReturn(zeroColMeta);
        when(zeroColMeta.getColumnCount()).thenReturn(0);
        final IllegalArgumentException zeroColError = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(zeroColConn, targetConn, "src", "dst"));
        assertEquals("No column found in table: src", zeroColError.getMessage());
    }

    // F143
    @Test
    void datasetImportBuilderColumnTypesReportsDuplicateNameAndRejectsConcurrentResize() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final IdentityHashMap<String, Type<?>> dupMap = new IdentityHashMap<>();
        dupMap.put(new String("id"), Type.of(Integer.class));
        dupMap.put(new String("id"), Type.of(Long.class));

        final IllegalArgumentException dupError = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(dupMap));
        assertTrue(dupError.getMessage().contains("'id'"), dupError.getMessage());

        final Map<String, Type<?>> resizingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 0;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Collections.singleton(Map.entry("id", Type.of(Integer.class)));
            }
        };
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(resizingMap));
    }

    // F144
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

    // F145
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

    // F146
    @Test
    void sameConnectionTableCopyReadsUnquotedIdentifierCaseOnce() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:d7_same_conn_copy;DB_CLOSE_DELAY=-1")) {
            final Connection spyConn = spy(conn);
            final DatabaseMetaData spyMeta = spy(conn.getMetaData());
            when(spyConn.getMetaData()).thenReturn(spyMeta);

            try (var st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS d7_copy_src");
                st.execute("DROP TABLE IF EXISTS d7_copy_dst");
                st.execute("CREATE TABLE d7_copy_src (ID INT, NAME VARCHAR(20))");
                st.execute("CREATE TABLE d7_copy_dst (ID INT, NAME VARCHAR(20))");
                st.execute("INSERT INTO d7_copy_src VALUES (1, 'a')");
            }

            assertEquals(1, DataTransferUtil.copy(spyConn, spyConn, "d7_copy_src", "d7_copy_dst"));
            verify(spyMeta, times(1)).storesUpperCaseIdentifiers();
        }
    }

    // F174
    @Test
    void copyTableBuilderColumnsDeclaresIllegalArgumentException() throws NoSuchMethodException {
        final Method dsColumns = DataTransferUtil.CopyTableFromDataSource.class.getMethod("columns", Collection.class);
        final Method connColumns = DataTransferUtil.CopyTableFromConnection.class.getMethod("columns", Collection.class);

        assertTrue(Arrays.asList(dsColumns.getExceptionTypes()).contains(IllegalArgumentException.class));
        assertTrue(Arrays.asList(connColumns.getExceptionTypes()).contains(IllegalArgumentException.class));
    }
}
