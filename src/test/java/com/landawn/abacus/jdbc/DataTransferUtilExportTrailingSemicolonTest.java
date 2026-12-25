package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * SQL-based CSV exports run the caller's text with its comments, but still drop trailing semicolons (and the whitespace
 * around them), which Oracle and Derby reject and which exports used to strip, including a terminator followed only by
 * comments ({@code SELECT 1; -- note}). The scan must use the connected product's syntax instead of applying the quote,
 * comment and identifier rules of another database.
 */
class DataTransferUtilExportTrailingSemicolonTest extends TestBase {

    private final List<String> preparedSql = new ArrayList<>();
    private final SQLException stop = new SQLException("stop after prepare");

    private Connection capturingConnection(final String product) throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            preparedSql.add(invocation.getArgument(0));
            throw stop;
        });
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(product);
        return conn;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "SELECT id FROM t;|SELECT id FROM t", "SELECT id FROM t ; ; |SELECT id FROM t",
            "SELECT /*+ FULL(t) */ id FROM t;;|SELECT /*+ FULL(t) */ id FROM t", "SELECT id FROM t /* tail */;|SELECT id FROM t /* tail */",
            "SELECT ';' FROM t|SELECT ';' FROM t" })
    void trailingSemicolonsAreRemovedAndTheRestIsKept(final String sql, final String expected) throws Exception {
        assertExportRuns(sql, expected, "H2");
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
        assertExportRuns(sql, expected, product);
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
        assertExportRuns(sql, sql, product);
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
        final Connection conn = capturingConnection(product);
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())));
        assertEquals(List.of(expected), preparedSql);
    }

    @Test
    void hsqlDbUnicodeWhitespaceAfterTheTerminatorIsRemoved() throws SQLException {
        final Connection conn = capturingConnection("HSQLDB");
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, "SELECT 1 FROM (VALUES(0));\u00A0", new StringWriter())));
        assertEquals(List.of("SELECT 1 FROM (VALUES(0))"), preparedSql);
    }

    @Test
    void unicodeSpacesInSqliteIdentifiersAreNotTrimmed() throws SQLException {
        final Connection conn = capturingConnection("SQLite");
        final String withTerminator = "SELECT 1 AS foo\u3000;";
        final String withoutTerminator = "SELECT 1 AS foo\u3000";
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, withTerminator, new StringWriter())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, withoutTerminator, new StringWriter())));
        assertEquals(List.of("SELECT 1 AS foo\u3000", "SELECT 1 AS foo\u3000"), preparedSql);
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
        final Connection conn = capturingConnection("Oracle");
        final DatabaseMetaData metadata = conn.getMetaData();
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, "SELECT 'C:\\' FROM dual;", new StringWriter())));
        verify(metadata, never()).getDatabaseProductVersion();
        assertEquals(List.of("SELECT 'C:\\' FROM dual"), preparedSql);
    }

    private void assertExportRuns(final String sql, final String expected, final String product) throws Exception {
        final Connection conn = capturingConnection(product);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(conn, sql).to(new StringWriter())));
        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(ds, sql, new StringWriter())));

        assertEquals(List.of(expected, expected, expected), preparedSql);
    }
}
