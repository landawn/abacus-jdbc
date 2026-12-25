/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringWriter;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DataTransferCsvExportBoundaryTest extends DataTransferUtilTestSupport {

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
}
