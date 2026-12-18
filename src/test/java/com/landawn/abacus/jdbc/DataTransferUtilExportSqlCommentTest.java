package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * SQL-based CSV exports run the caller's SELECT text: optimizer hints and MySQL executable comments must reach the driver.
 */
class DataTransferUtilExportSqlCommentTest extends TestBase {

    private final List<String> preparedSql = new ArrayList<>();
    private final SQLException stop = new SQLException("stop after prepare");

    private Connection capturingConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            preparedSql.add(invocation.getArgument(0));
            throw stop;
        });
        return conn;
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT /*+ FULL(t) */ * FROM t", "SELECT /*!40001 SQL_NO_CACHE */ id FROM t",
            "SELECT /*+ MAX_EXECUTION_TIME(1000) */ id, name FROM t WHERE id > 0" })
    void connectionExportsPrepareTheCallersSqlWithItsComments(final String sql, @TempDir final Path directory) throws Exception {
        final Connection conn = capturingConnection();

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, directory.resolve("a.csv").toFile())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(conn, sql).to(new StringWriter())));

        final File file = directory.resolve("b.csv").toFile();
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(conn, sql).to(file)));

        assertEquals(List.of(sql, sql, sql, sql), preparedSql);
    }

    @Test
    void dataSourceExportPreparesTheCallersSqlWithItsComments() throws Exception {
        final Connection conn = capturingConnection();
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        final String sql = "SELECT /*+ INDEX(t t_idx) */ id FROM t";

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(ds, sql, new StringWriter())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(ds, sql).to(new StringWriter())));

        assertEquals(List.of(sql, sql), preparedSql);
    }
}
