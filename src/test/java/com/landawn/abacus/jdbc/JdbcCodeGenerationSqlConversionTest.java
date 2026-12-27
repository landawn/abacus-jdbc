package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.DollarQuoteMode;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

class JdbcCodeGenerationSqlConversionTest extends JdbcCodeGenerationUtilTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "DuckDB", "CockroachDB" })
    void escapeStringContinuationsKeepSqlDelimitersInsideTheValue(final String product) throws SQLException {
        final String value = "E'first'\n 'second'\n 'it\\'s ), still text'";
        assertEquals("UPDATE records SET note = " + value + ", score = ? WHERE id = ?", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting(product), "INSERT INTO records(note, score) VALUES (" + value + ", ?)", "id = ?"));
    }

    @Test
    void escapeStringContinuationsInsideSubscriptsPreserveBracketBalance() throws SQLException {
        final String expression = "items[length(e'first' -- continued\r\n 'it\\'s ] here')]";
        final int bracket = expression.indexOf('[');
        assertTrue(
                JdbcCodeGenerationUtil.startsArrayExpression(expression, bracket, 0, bracket, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
        assertEquals("UPDATE records SET note = " + expression + ", score = 2 WHERE id = 7", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting("PostgreSQL"), "INSERT INTO records(note, score) VALUES (" + expression + ", 2)", "id = 7"));
    }

    @Test
    void escapeStringContinuationRequiresAClosingQuoteAfterAnEscapedApostrophe() throws SQLException {
        final DataSource source = dataSourceReporting("PostgreSQL");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(source,
                "INSERT INTO records(note, score) VALUES (E'first'\n 'dangling\\', 2)", "id = 7"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "values_col[1 + /* ], ignored */ 2]", "values_col[1 -- ]\r\n + 1]", "values_col[fn(1, nested[2])]", "values_col[$tag$]$tag$]",
            "values_col[\"]\"]", "values_col['a]b']", "values_col[`odd]`]", "values_col[$1]" })
    void startsArrayExpression_ignoresDelimitersInsideSubscriptTokens(final String sql) {
        final int bracket = sql.indexOf('[');
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(sql, bracket, 0, bracket, SqlCommentStyle.FLAT_BLOCKS, false, -1, DollarQuoteMode.FULL));
        assertFalse(JdbcCodeGenerationUtil.startsArrayExpression(sql, bracket, 0, bracket, SqlCommentStyle.FLAT_BLOCKS, true, -1, DollarQuoteMode.FULL));
    }

    @ParameterizedTest
    @ValueSource(strings = { "col[", "col[1", "col[1)]", "col[fn(1]", "col[1 /* unterminated ]", "col[$tag$open]", "col[1]]", "col[1 -- ignored ]",
            "col['open]", "col[nested[1]", "col[#{a]" })
    void startsArrayExpression_requiresACompleteBalancedSubscript(final String sql) {
        assertFalse(JdbcCodeGenerationUtil.startsArrayExpression(sql, 3, 0, 3, SqlCommentStyle.FLAT_BLOCKS, false, -1, DollarQuoteMode.FULL));
    }

    @Test
    void convertInsertSqlToUpdateSql_keepsCommasAndCommentsInsideSubscriptExpressions() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        final String subscript = "scores[coalesce(a, b) /* ] , */ + 1]";
        final String sql = "INSERT INTO ratings(score, name) VALUES (" + subscript + ", ?)";

        assertEquals("UPDATE ratings SET score = " + subscript + ", name = ? WHERE id = ?",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, sql, "id = ?"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "H2", "HSQL Database Engine", "PostgreSQL", "Microsoft SQL Server", "SQLite", "Oracle" })
    void standardSqlStringsCanEndInBackslashes(final String product) throws SQLException {
        assertEquals("UPDATE records SET path = 'C:\\', score = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting(product), "INSERT INTO records(path, score) VALUES ('C:\\', 1)"));
    }

    @Test
    void sqliteColumnNamedEDoesNotEscapeTheClosingQuoteOfItsAlias() throws SQLException {
        final String expression = "(SELECT e'path\\' FROM records)";
        assertEquals("UPDATE history SET score = " + expression + ", id = 1", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"),
                "INSERT INTO history(score, id) VALUES (" + expression + ", 1)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { " -- note\r  \n", " -- note\r ) ,\n", " -- note\r /* \n", " -- note\r\n" })
    void sqliteLineCommentsContinueThroughCarriageReturns(final String comment) throws SQLException {
        // Losing the LF lets SQLite treat the second assignment and WHERE as part of the comment.
        assertEquals("UPDATE records SET a = 1" + comment + ", b = 2 WHERE id = 1", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"), "INSERT INTO records(a, b) VALUES (1" + comment + ", 2)", "id = 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB", "CockroachDB" })
    void conversionPreservesTheLineFeedAfterABareCarriageReturn(final String product) throws SQLException {
        for (final String marker : "CockroachDB".equals(product) ? List.of("--") : List.of("--", "#")) {
            // The first close parenthesis and comma are still part of the comment.
            final String comment = " " + marker + " note\r ) ,\n";
            assertEquals("UPDATE records SET a = 1" + comment + ", b = 2 WHERE id = 1", JdbcCodeGenerationUtil
                    .convertInsertSqlToUpdateSql(dataSourceReporting(product), "INSERT INTO records(a, b) VALUES (1" + comment + ", 2)", "id = 1"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "$a$", "$a\u0301$", "$price$col" })
    void sqliteDollarParametersStaySeparate(final String marker) throws SQLException {
        assertEquals("UPDATE records SET a = " + marker + ", b = " + marker, JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"),
                "INSERT INTO records(a, b) VALUES (" + marker + ", " + marker + ")"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "$x\u3000", ":x\u2003", "@x\u2028", "#x\u3000" })
    void sqliteParametersKeepSignificantNonAsciiSpaces(final String marker) throws SQLException {
        // SQLite assigns separate parameter indexes to these names. Stripping both would bind the same value twice.
        final String other = marker.substring(0, marker.length() - 1);
        assertEquals("UPDATE records SET a = " + marker + ", b = " + other, JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"),
                "INSERT INTO records(a, b) VALUES ( " + marker + "  , " + other + " )"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "$ns::name(o'neil)", ":v(a[b)", "@v(foo--)", "#v(foo/*)", "$::v(a(b)", "$name(a,b)", "$v(x\u3000')" })
    void sqliteParameterSuffixesCanContainSqlPunctuation(final String marker) throws SQLException {
        assertEquals("UPDATE records SET a = " + marker + ", b = ? WHERE id = ?", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"), "INSERT INTO records(a, b) VALUES (" + marker + ", ?)", "id = ?"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "#1((a)", "$arg((first second)", ":arg((a\tb)", "@arg((x\ny)" })
    void sqliteInvalidParameterSuffixesCannotHideAnUnbalancedExpression(final String expression) throws SQLException {
        // An extra '(' belongs to a parameter name only inside a valid suffix. SQLite reserves # followed by digits.
        final DataSource sqlite = dataSourceReporting("SQLite");
        final String sql = "INSERT INTO records(a, b) VALUES (" + expression + ", ?)";
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(sqlite, sql));
    }

    @ParameterizedTest
    @ValueSource(strings = { "records(a\u3000)", "records(/* name */ \u3000b)", "\u3000records(a)", "records\u3000(a)", "main.\u3000records(a)" })
    void sqliteIdentifiersCannotLoseSignificantSpaces(final String target) throws SQLException {
        final DataSource sqlite = dataSourceReporting("SQLite");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(sqlite, "INSERT INTO " + target + " VALUES (1)"));
    }

    @Test
    void sqliteValueExpressionsRetainSignificantSpacesAtBothEnds() throws SQLException {
        final String sql = "INSERT INTO records(a /* \u3000 */, b) VALUES ( \u3000fn(), 34 COLLATE nocase\u3000 )";
        assertEquals("UPDATE records SET a = \u3000fn(), b = 34 COLLATE nocase\u3000",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"), sql));
    }

    @ParameterizedTest
    @ValueSource(strings = { "x\u3000$x", "\uD801\uDC00$x" })
    void sqliteDollarInsideAFunctionNameDoesNotStartAParameter(final String name) throws SQLException {
        final String expression = name + "(')')";
        assertEquals("UPDATE records SET a = " + expression + ", b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"), "INSERT INTO records(a, b) VALUES (" + expression + ", 2)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "Snowflake" })
    void standaloneArrayLiteralsKeepTheirInternalDelimiters(final String product) throws SQLException {
        final String array = "[['], )', 'item'], [']', ',']]";
        assertEquals("UPDATE records SET a = " + array + ", b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting(product), "INSERT INTO records(a, b) VALUES (" + array + ", 2)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "$𐐀$),$𐐀$", "$e\u0301$),$e\u0301$", "items[length($𐐀$]),$𐐀$)]", "𐐀$tag$name", "$名$名字$),$名$" })
    void postgresqlDollarTagsAndIdentifiersMayContainNonAsciiCharacters(final String expression) throws SQLException {
        assertEquals("UPDATE history SET score = " + expression + ", id = 1", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting("PostgreSQL"), "INSERT INTO history(score, id) VALUES (" + expression + ", 1)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "E", "e" })
    void standardAndEscapeStringsUseTheirOwnQuotingRulesInsideSubscripts(final String prefix) throws SQLException {
        final String expression = "items[length('a]\\') + length(" + prefix + "'b\\'c,]')]";
        assertEquals("UPDATE records SET score = " + expression + ", id = 1", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSourceReporting("PostgreSQL"), "INSERT INTO records(score, id) VALUES (" + expression + ", 1)"));
    }

    @Test
    void slashCommentsAreRecognizedOnH2ButNotOnPostgreSql() throws SQLException {
        final String insert = "INSERT INTO records(score // ignored ) ,\r\n, id) VALUES (10 // also ignored ) ,\n, 1)";
        assertEquals("UPDATE records SET score = 10 // also ignored ) ,\n, id = 1 WHERE id = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("H2"), insert, "id = 1"));

        // A different database can use // as an operator. Do not skip the comma after it.
        assertEquals("UPDATE records SET score = 10 // 2, id = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("PostgreSQL"), "INSERT INTO records(score, id) VALUES (10 // 2, 1)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"a\\b\"(id)", "\"a\\\"(id)", "\"a\"\"b\"(id)", "[a]]b](id)" })
    void columnListScannerSkipsEscapedDelimiters(final String sql) throws Exception {
        final java.lang.reflect.Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("findColumnListOpeningParenthesis", String.class, int.class);
        method.setAccessible(true);

        assertEquals(sql.indexOf("(id)"), (int) method.invoke(null, sql, 0));
    }

    @ParameterizedTest
    @ValueSource(strings = { "INSERT INTO \"records(id) VALUES (1)", "INSERT INTO [records(id) VALUES (1)", "INSERT INTO records(id) VALUES ('one)",
            "INSERT INTO records(id) VALUES (E'one\\')", "INSERT INTO records(id) VALUES (\"one)", "INSERT INTO records(id) VALUES (`one)" })
    void conversionRejectsUnclosedDelimitedIdentifiersAndValues(final String sql) throws SQLException {
        final DataSource ds = dataSourceReporting("PostgreSQL");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, sql));
    }

    @Test
    void conversionPreservesValidationErrorsAndAddsSqlContextToUnexpectedFailures() throws SQLException {
        final String sql = "INSERT INTO records(score) VALUES (?)";
        final var invalid = new IllegalArgumentException("Invalid table name");
        final var unexpected = new IllegalStateException("Identifier rendering failed");

        try (var identifiers = Mockito.mockStatic(SqlIdentifierUtil.class)) {
            identifiers.when(() -> SqlIdentifierUtil.renderTableName(ArgumentMatchers.eq("records"), ArgumentMatchers.any())).thenThrow(invalid, unexpected);

            assertSame(invalid, assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, sql)));
            final var wrapped = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, sql));
            assertSame(unexpected, wrapped.getCause());
            assertTrue(wrapped.getMessage().contains(sql));
        }

        assertEquals("UPDATE records SET score = ?", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, sql));
    }

    @Test
    void inferredSubscriptsStopAtTheFromClauseAfterABracketedAlias() throws SQLException {
        final String expression = "(SELECT abs(1) [a[b] /* alias */ fRoM [c]]d])";
        assertEquals("UPDATE records SET score = " + expression,
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("H2"), "INSERT INTO records(score) VALUES (" + expression + ")"));
    }

    @Test
    void bracketedAliasWithAnApostropheIsNotAnArraySubscript() throws SQLException {
        final String value = "(SELECT n [customer's number] FROM numbers)";
        assertEquals("UPDATE records SET score = " + value + ", id = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("SQLite"), "INSERT INTO records(score, id) VALUES (" + value + ", 1)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "items[length($q$),]$q$)]", "items[length('a''b')]", "items[$1]", "items[$1 + $2]", "items[index$tag$]", "matrix[1][2]",
            "\"items\"[coalesce(i, 3)]", "(ARRAY[2, 4])[1]", "items[length($_x_2$),]$_x_2$)]", "items[i_$part$2]", "items[i$$part$2]",
            "items[(SELECT indices[1] FROM offsets)]", "items[indices[1] + 1]" })
    void conversionPreservesQuotedAndParameterizedArraySubscripts(final String expression) throws SQLException {
        final DataSource dataSource = dataSourceReporting("PostgreSQL");

        assertEquals("UPDATE records SET score = " + expression + ", id = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO records(score, id) VALUES (" + expression + ", 1)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "VALUES", "VALUES_1 (?)", "VALUES2 (?)", "VALUES ?", "VALUES (1 /* open /* nested */" })
    void conversionRejectsIncompleteOrMisleadingValuesClauses(final String suffix) throws SQLException {
        final DataSource dataSource = dataSourceReporting("PostgreSQL");
        final String sql = "INSERT INTO records(score) " + suffix;

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, sql));
    }

    @ParameterizedTest
    @ValueSource(strings = { "INSERT", "INSERTINTO records(id) VALUES (1)", "INSERT INTO", "INSERT INTO(records) VALUES (1)", "INSERT (id) VALUES (1)" })
    void conversionRejectsIncompleteInsertKeywords(final String sql) throws SQLException {
        final DataSource dataSource = dataSourceReporting("PostgreSQL");

        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, sql)).getMessage()
                .contains("Not an INSERT INTO SQL"));
    }

    // convertInsertSqlToUpdateSql(DataSource, insertSql) - line 1762
    @Test
    public void testConvertInsertSqlToUpdateSql_DataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String insertSql = "INSERT INTO order_history(id, status) VALUES (1, 'OPEN')";
        String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, insertSql);
        assertNotNull(updateSql);
        assertTrue(updateSql.startsWith("UPDATE"));
        assertTrue(updateSql.contains("SET"));
    }

    // convertInsertSqlToUpdateSql(DataSource, insertSql, whereClause) - line 1795
    @Test
    public void testConvertInsertSqlToUpdateSql_DataSource_WithWhereClause() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String insertSql = "INSERT INTO order_history(status) VALUES ('CLOSED')";
        String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, insertSql, "id = 42");
        assertNotNull(updateSql);
        assertTrue(updateSql.startsWith("UPDATE"));
        assertTrue(updateSql.contains("WHERE id = 42"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_PreservesJdbcPlaceholders() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String insertSql = "INSERT INTO order_history(id, status) VALUES (?, ?)";
        String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, insertSql, "id = ?");

        assertEquals("UPDATE order_history SET id = ?, status = ? WHERE id = ?", updateSql);
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_PreservesLineCommentBoundaries() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET id = 1 -- first value\n, status = 2 -- last value\n WHERE id = 42", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id, status) VALUES (1 -- first value\n, 2 -- last value\n)", "id = 42"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\n", "\r", "\r\n" })
    void conversionKeepsTheOriginalLineBreakAfterTrailingComments(final String eol) throws SQLException {
        final String insert = "INSERT INTO t(a, b) VALUES (1 -- first" + eol + "    , 2 -- second" + eol + "  )";
        final String expected = "UPDATE t SET a = 1 -- first" + eol + ", b = 2 -- second" + eol + " WHERE id = 3";
        assertEquals(expected, JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("HSQL Database Engine"), insert, "id = 3"));
    }

    @Test
    void hsqldbLineEndingAdjustmentLeavesLiteralAndBlockCommentTextAlone() throws SQLException {
        final String expression = "CONCAT('a --\nb', /* --\n */ 'c')";
        final String insert = "INSERT INTO t(a, b) VALUES (" + expression + " -- first\n, 2 -- second\n + 3)";
        final String where = "id = 3\r\n AND active = 1";
        assertEquals("UPDATE t SET a = " + expression + " -- first\r\n, b = 2 -- second\r\n + 3 WHERE " + where,
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("HSQL Database Engine"), insert, where));
        assertEquals("UPDATE t SET a = " + expression + " -- first\n, b = 2 -- second\n + 3 WHERE " + where,
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("H2"), insert, where));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_IgnoresPunctuationInsideValueComments() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET id = 1 /* ), ' */ + 2, status = 3 -- ), ' ignored\n WHERE id = 42", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id, status) VALUES (1 /* ), ' */ + 2, 3 -- ), ' ignored\n)", "id = 42"));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id) VALUES (1 /* unclosed )"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_NestsBlockCommentsForPostgreSqlSqlServerAndH2() throws SQLException {
        for (final String productName : List.of("PostgreSQL", "Microsoft SQL Server", "H2")) {
            final DataSource nesting = dataSourceReporting(productName);

            assertEquals("UPDATE order_history SET id = 1 /* outer /* ), */ inner */ + 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id) VALUES (1 /* outer /* ), */ inner */ + 2)"),
                    productName);
            // The inner opener keeps the comment open, so the closing parenthesis is never found.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id, status) VALUES (1 /* a /* b */, 2)"),
                    productName);
            // "--" always starts a comment outside MySQL/MariaDB, hiding the rest of the line.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id, status) VALUES (5--1, 2)"), productName);
            // "#" is an operator here (bitwise XOR in PostgreSQL), not a comment.
            assertEquals("UPDATE order_history SET id = 5 # 3, status = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id, status) VALUES (5 # 3, 2)"), productName);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "DB2/LINUXX8664", "Apache Derby", "Vertica Database" })
    void convertInsertSqlToUpdateSql_nestedBlockCommentOnOtherNestingDatabases_isOneComment(final String productName) throws SQLException {
        final DataSource nesting = dataSourceReporting(productName);

        assertEquals("UPDATE order_history SET id = 1 /* outer /* inner */ , ) */, status = 2 WHERE id = 3", JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id, status) VALUES (1 /* outer /* inner */ , ) */, 2)", "id = 3"));
        assertEquals("UPDATE order_history SET id = 1, status = 2", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting,
                "INSERT INTO order_history(id /* a /* b */ , */, status) VALUES (1, 2) /* outer /* inner */ done */"));
        // The inner opener keeps the comment open, so the closing parenthesis is never found.
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(nesting, "INSERT INTO order_history(id, status) VALUES (1 /* a /* b */, 2)"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_DoesNotNestBlockCommentsForOtherDatabases() throws SQLException {
        for (final String productName : List.of("SQLite", "Oracle", "HSQL Database Engine", "SomeOtherDatabase")) {
            final DataSource flat = dataSourceReporting(productName);

            // The first "*/" closes the comment, so the second "/*" is plain comment text.
            assertEquals("UPDATE order_history SET id = 1 /* literal /* marker */ + 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(flat, "INSERT INTO order_history(id) VALUES (1 /* literal /* marker */ + 2)"),
                    productName);
            assertEquals("UPDATE order_history SET id = 1 /* a /* b */, status = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(flat, "INSERT INTO order_history(id, status) VALUES (1 /* a /* b */, 2)"), productName);
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(flat, "INSERT INTO order_history(id, status) VALUES (5--1, 2)"), productName);
            assertEquals("UPDATE order_history SET id = 5 # 3, status = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(flat, "INSERT INTO order_history(id, status) VALUES (5 # 3, 2)"), productName);
        }
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_UsesMySqlCommentRules() throws SQLException {
        for (final String productName : List.of("MySQL", "MariaDB")) {
            final DataSource mySql = dataSourceReporting(productName);

            // MySQL block comments do not nest: the first "*/" closes the comment.
            assertEquals("UPDATE order_history SET id = 1 /* a /* b */, status = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO order_history(id, status) VALUES (1 /* a /* b */, 2)"));
            // "--" without following whitespace is two minus signs in MySQL.
            assertEquals("UPDATE order_history SET id = 5--1, status = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO order_history(id, status) VALUES (5--1, 2)"));
            // "-- " followed by whitespace or a control character is still a line comment.
            assertEquals("UPDATE order_history SET id = 1 -- c\n, status = 2 --\t),\n",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO order_history(id, status) VALUES (1 -- c\n, 2 --\t),\n)"));
            assertEquals("UPDATE t SET a = 1 --\u007f),\n, b = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a, b) VALUES (1 --\u007f),\n, 2)"));
        }
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_TerminatesMySqlHashComments() throws SQLException {
        for (final String productName : List.of("MySQL", "MariaDB")) {
            final DataSource mySql = dataSourceReporting(productName);

            // Without the retained newline, "# note" would comment out the WHERE clause and update every row.
            assertEquals("UPDATE t SET a = 99 # note\n WHERE id = 1",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a) VALUES (99 # note\n)", "id = 1"));
            // Commas and parentheses inside a "#" comment do not split or close the value list.
            assertEquals("UPDATE t SET a = 1 # ), x\n, b = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a, b) VALUES (1 # ), x\n, 2)"));
            // Column-list "#" comments are removed before the names are validated.
            assertEquals("UPDATE t SET a = 1, b = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a # first, (x)\n, b) VALUES (1, 2)"));
            // "#" inside a quoted value is text.
            assertEquals("UPDATE t SET a = '#1'", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a) VALUES ('#1')"));
            // A "#" comment reaching the end of the statement leaves the value list unclosed.
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a) VALUES (1 # )"));
        }
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_MySqlHashBracePlaceholderIsNotAComment() throws SQLException {
        for (final String productName : List.of("MySQL", "MariaDB")) {
            final DataSource mySql = dataSourceReporting(productName);

            // A #{name} named parameter is not a MySQL '#' comment; reading it as one hid the rest of the line and
            // rejected valid named SQL with "unclosed parenthesis".
            assertEquals("UPDATE t SET a = #{a}, b = #{b} WHERE id = #{id}",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a, b) VALUES (#{a}, #{b})", "id = #{id}"), productName);
            assertEquals("UPDATE t SET a = (#{a} + 1), b = #{b}",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a, b) VALUES ((#{a} + 1), #{b});"), productName);
            // A '#' that does not open a placeholder still starts a line comment, which keeps its terminating newline.
            assertEquals("UPDATE t SET a = #{a}, b = 1 # {b}, )\n WHERE id = 2",
                    JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mySql, "INSERT INTO t(a, b) VALUES (#{a}, 1 # {b}, )\n)", "id = 2"), productName);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "PostgreSQL", "H2", "SQLite" })
    void conversionPreservesNamedParameterAttributes(final String product) throws SQLException {
        final String sql = "INSERT INTO records(a, b) VALUES (#{ a, jdbcType=BIGINT }, #{b:INTEGER})";
        final String update = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting(product), sql, "id = #{id}");
        assertEquals("UPDATE records SET a = #{ a, jdbcType=BIGINT }, b = #{b:INTEGER} WHERE id = #{id}", update);
        assertEquals(List.of("a", "b", "id"), com.landawn.abacus.query.ParsedSql.parse(update).namedParameters());
    }

    @ParameterizedTest
    @ValueSource(strings = { "#{map['}'], jdbcType=INTEGER}", "#{a /* } */ , jdbcType=INTEGER}", "#{a -- }\n, jdbcType=INTEGER}", "#{a/b-c, jdbcType=INTEGER}",
            "items[#{map['}'], jdbcType=INTEGER}]" })
    void parameterEndSkipsQuotedKeysAndComments(final String expression) throws SQLException {
        final DataSource source = dataSourceReporting("PostgreSQL");
        assertEquals("UPDATE records SET a = " + expression + ", b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(source, "INSERT INTO records(a, b) VALUES (" + expression + ", 2)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "#{a", "#{a #{b}", "#{a['key]}", "#{a /* }", "ARRAY[#{a]" })
    void conversionRejectsIncompleteNamedValues(final String expression) throws SQLException {
        final DataSource source = dataSourceReporting("MySQL");
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(source, "INSERT INTO records(a, b) VALUES (" + expression + ", 2)", "id = 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "#{}", "#{ }", "#{\t}" })
    void mysqlBlankHashMarkersKeepTheTerminatingLineFeed(final String comment) throws SQLException {
        assertEquals("UPDATE records SET a = 1 " + comment + "\n WHERE id = 2", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("MySQL"),
                "INSERT INTO records(a) VALUES (1 " + comment + "\n)", "id = 2"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RemovesColumnListComments() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET id = 1, status = 2 WHERE id = 42", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource,
                "INSERT INTO order_history(id /* pk, (x) */, -- ), '\n status -- last\n) VALUES (1, 2)", "id = 42"));
        // The parser keeps the quoted name intact before the rendering policy rejects it.
        final IllegalArgumentException quotedNameFailure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(`a--b`) VALUES (1)"));
        assertTrue(quotedNameFailure.getMessage().contains("quoting is disabled"), quotedNameFailure.getMessage());
        assertTrue(quotedNameFailure.getMessage().contains("a--b"), quotedNameFailure.getMessage());
        // A column entry consisting only of a comment is empty.
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id, /* none */) VALUES (1, 2)"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_PreservesNamedParametersAndQuotedCommas() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String insertSql = "INSERT INTO order_history(id, status, name) VALUES (:id, :status, 'A,B')";
        String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, insertSql);

        assertEquals("UPDATE order_history SET id = :id, status = :status, name = 'A,B'", updateSql);
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_AcceptsTrailingSemicolon() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET id = 1, status = 'OPEN'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id, status) VALUES (1, 'OPEN');"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_AcceptsSqlWhitespaceBetweenKeywords() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET id = 1, status = 'OPEN'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, " \nINSERT\t \tINTO\r\n order_history(id, status) VALUES (1, 'OPEN')"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_IgnoresParenthesisInsideQuotedTableIdentifier() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO \"audit(log)\"(id) VALUES (1)"));
        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        assertTrue(failure.getMessage().contains("audit(log)"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "q'[it's ), /* text */]'", "NQ'{he said 'x', )}'", "Q'!don't, -- split!'", "nq'<it's a (test), too>'", "q'(it's, ) here)'",
            "q'\uD83D\uDE00it's a comma, )\uD83D\uDE00'" })
    void oracleAlternativeQuotedValuesRemainIntact(final String literal) throws SQLException {
        final DataSource oracle = dataSourceReporting("Oracle");
        assertEquals("UPDATE t SET note = trim(" + literal + "), id = 1 WHERE flag = 0",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(oracle, "INSERT INTO t(note, id) VALUES (trim(" + literal + "), 1)", "flag = 0"));
    }

    @Test
    void oracleAlternativeQuotesRequireAnEndingDelimiter() throws SQLException {
        final DataSource oracle = dataSourceReporting("Oracle");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(oracle, "INSERT INTO t(a) VALUES (q'[missing')"));
        // A q at the end of a longer identifier does not begin an alternative quote.
        assertEquals("UPDATE t SET a = seq'abc'", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(oracle, "INSERT INTO t(a) VALUES (seq'abc')"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_PreservesDialectQuotedValues() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET name = 'A\\'B,C', status = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(name, status) VALUES ('A\\'B,C', 1)"));
        assertEquals("UPDATE order_history SET name = $tag$A,B)C$tag$, status = 1",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(name, status) VALUES ($tag$A,B)C$tag$, 1)"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_DollarInsideIdentifierDoesNotOpenDollarQuote() throws SQLException {
        final DataSource postgreSql = dataSourceReporting("PostgreSQL");

        // PostgreSQL (like Oracle and MySQL) allows '$' inside identifiers: the "$y$" in x$y$z is not a dollar-quote opener,
        // so it must not swallow the rest of the statement.
        assertEquals("UPDATE t SET a = x$y$z, b = 2", JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(postgreSql, "INSERT INTO t(a, b) VALUES (x$y$z, 2)"));
        assertEquals("UPDATE t SET a = seq$a$b.nextval + 1, b = (c$d$e)",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(postgreSql, "INSERT INTO t(a, b) VALUES (seq$a$b.nextval + 1, (c$d$e))"));
        // A dollar quote that does not follow an identifier character is still recognized.
        assertEquals("UPDATE t SET a = $q$1,2)$q$, b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(postgreSql, "INSERT INTO t(a, b) VALUES ($q$1,2)$q$, 2)"));
        // Underscore, digit, '$' and non-ASCII letters are identifier characters too.
        assertEquals("UPDATE t SET a = x_$y$z, b = x1$y$z, c = x$$y$z, d = é$y$z",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(postgreSql, "INSERT INTO t(a, b, c, d) VALUES (x_$y$z, x1$y$z, x$$y$z, é$y$z)"));
        // Right after an operator, comma or opening parenthesis a dollar quote still opens.
        assertEquals("UPDATE t SET a = 'p'||$q$,)$q$, b = ($q$)$q$)",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(postgreSql, "INSERT INTO t(a, b) VALUES ('p'||$q$,)$q$,($q$)$q$))"));
    }

    // The input already contains SQL-escaped quotes. Preserve both quotes in the output.
    @Test
    public void testConvertInsertSqlToUpdateSql_EscapesSingleQuotesInStringValues() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);

        final String insertSql = "INSERT INTO t(name) VALUES ('test')";
        final String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, insertSql);

        assertNotNull(updateSql);
        assertTrue(updateSql.startsWith("UPDATE"));
        // The string value should be wrapped in single quotes in the SET clause
        assertTrue(updateSql.contains("= 'test'"), "Output SQL should quote the string value: " + updateSql);
    }

    // No '(' after the table name -> "Missing column list in SQL" (L1932).
    @Test
    public void testConvertInsertSqlToUpdateSql_MissingColumnList() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t"));
        assertTrue(ex.getMessage().contains("Missing column list in SQL"), ex.getMessage());
    }

    // Column list present but no VALUES keyword -> "Missing VALUES clause in SQL" (L1942);
    // also exercises indexOfIgnoreCase returning -1 (L1992).
    @Test
    public void testConvertInsertSqlToUpdateSql_MissingValuesClause() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(a)"));
        assertTrue(ex.getMessage().contains("Missing VALUES clause in SQL"), ex.getMessage());
    }

    // VALUES keyword present but no '(' after it -> "Missing VALUES list in SQL" (L1948).
    @Test
    public void testConvertInsertSqlToUpdateSql_MissingValuesList() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(a) VALUES 1"));
        assertTrue(ex.getMessage().contains("Missing VALUES list in SQL"), ex.getMessage());
    }

    // The disabled quoting policy should report the decoded identifier, including the embedded quote.
    @Test
    public void testConvertInsertSqlToUpdateSql_DoubledQuoteIdentifier() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(\"a\"\"b\") VALUES (1)"));
        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        assertTrue(failure.getMessage().contains("a\"b"), failure.getMessage());
    }

    // The doubled closing bracket belongs to the delimited identifier.
    @Test
    public void testConvertInsertSqlToUpdateSql_BracketIdentifier() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t([a]]b]) VALUES (1)"));
        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        assertTrue(failure.getMessage().contains("a]b"), failure.getMessage());
    }

    // An escaped quote and a comma inside the literal belong to one value.
    @Test
    public void testConvertInsertSqlToUpdateSql_EscapedSingleQuoteInValue() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(a) VALUES ('it''s')");
        assertEquals("UPDATE t SET a = 'it''s'", updateSql);
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsAdditionalValueTuples() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id, status) VALUES (1, 'OPEN'), (2, 'CLOSED')"));

        assertTrue(thrown.getMessage().contains("single VALUES tuple"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsStatementPrefix() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil
                .convertInsertSqlToUpdateSql(dataSource, "DELETE FROM audit_log; INSERT INTO order_history(id, status) VALUES (1, 'OPEN')"));

        assertTrue(thrown.getMessage().contains("Not an INSERT INTO SQL"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsMissingTableName() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO (id, status) VALUES (1, 'OPEN')"));

        assertTrue(thrown.getMessage().contains("Missing table name"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsTokensAroundValuesClause() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id) garbage VALUES (1)"));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id) NOTVALUES (1)"));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(id) VALUES garbage (1)"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsUnsafeTableFragment() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO t; DROP TABLE audit; -- (id) VALUES (1)"));
        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_InvalidSql_ThrowsIllegalArgument() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);

        // Malformed SQL — missing parentheses/values — exercises the catch-all wrapper.
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "garbage sql"));
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_BlankWhereClauseIsOmitted() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        assertEquals("UPDATE order_history SET status = 'CLOSED'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, "INSERT INTO order_history(status) VALUES ('CLOSED')", "   "));
    }

    // An empty token in the column list -> "Empty item in SQL list" (L2107).
    @Test
    public void testConvertInsertSqlToUpdateSql_EmptyColumn() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t() VALUES (1)"));
        assertTrue(ex.getMessage().contains("Empty item in SQL list"), ex.getMessage());
    }

    @Test
    public void testConvertInsertSqlToUpdateSql_RejectsExplicitSimpleIdentifiers() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO \"events\"(\"id\") VALUES (1)"));
        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
    }

    // convertInsertSqlToUpdateSql edge cases (lines 1816-1817 column/value count mismatch
    // and 1842-1843 catch-all Exception path).

    @Test
    public void testConvertInsertSqlToUpdateSql_ColumnValueCountMismatch_ThrowsIllegalArgument() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);

        // Two columns, one value -> should throw IllegalArgumentException.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(a,b) VALUES (1)"));
        assertTrue(ex.getMessage().contains("Column count"), "Should preserve the specific column/value count mismatch message: " + ex.getMessage());
    }

    // Report an unclosed parenthesis without echoing the full SQL text.
    @Test
    public void testConvertInsertSqlToUpdateSql_UnclosedParenthesis() throws SQLException {
        final DataSource ds = dataSourceReturningConnection();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO t(a"));
        assertTrue(ex.getMessage().contains("unclosed parenthesis"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "INSERT INTO t(a)) VALUES (1)", "INSERT INTO t(a) VALUES (1))", "INSERT INTO t(a) VALUES ('abc)",
            "INSERT INTO t(a) VALUES (fn(1, 2)", "INSERT INTO t(a) VALUES (ARRAY[1, 2)", "INSERT INTO t(a) VALUES ($tag$abc)",
            "INSERT INTO t(a) VALUES (ARRAY[fn(1, 2]))", "INSERT INTO t(a) VALUES (fn(ARRAY[1, 2)])", "INSERT INTO t(a, b) VALUES (1, /* missing */)",
            "INSERT INTO t(a, b) VALUES (-- missing\n, 2)" })
    void conversionRejectsUnbalancedTokensAndMissingExpressions(final String sql) throws SQLException {
        final DataSource ds = dataSourceReporting("PostgreSQL");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, sql));
    }

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "Microsoft SQL Server", "SQLite", "DuckDB", "Snowflake", "H2" })
    void conversionRejectsStrayClosersOutsideQuotedTokensAndEscapes(final String product) throws SQLException {
        final DataSource ds = dataSourceReporting(product);
        for (final String expression : List.of("1]", "1}", "fn(1])", "fn(1})", "{fn NOW()}}", "#{id}]")) {
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO records(a, b) VALUES (" + expression + ", 2)"), expression);
        }

        final String values = "{fn CONCAT(']', '}')} /* ] } */";
        assertEquals("UPDATE records SET a = " + values + ", b = #{id}",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, "INSERT INTO records(a, b) VALUES (" + values + ", #{id})"));
    }

    @Test
    void mysqlExecutableCommentsCanSupplyAValue() throws SQLException {
        final DataSource mysql = dataSourceReporting("MySQL");
        assertEquals("UPDATE t SET a = /*!80000 42 */, b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(mysql, "INSERT INTO t(a, b) VALUES (/*!80000 42 */, 2)"));
        assertEquals("UPDATE t SET a = /*M!100100 42 */, b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting("MariaDB"), "INSERT INTO t(a, b) VALUES (/*M!100100 42 */, 2)"));
    }

    // isSimpleSqlIdentifier returns false for empty/null input. Every public caller guards against
    // empty identifiers, so this branch is exercised directly. The logic now lives in the shared
    // package-private SqlIdentifierUtil (previously duplicated here and in DataTransferUtil).
    @Test
    public void testIsSimpleSqlIdentifier_EmptyAndNull() {
        assertFalse(com.landawn.abacus.jdbc.SqlIdentifierUtil.isSimpleSqlIdentifier("")); // empty
        assertFalse(com.landawn.abacus.jdbc.SqlIdentifierUtil.isSimpleSqlIdentifier(null)); // null
        assertFalse(com.landawn.abacus.jdbc.SqlIdentifierUtil.isSimpleSqlIdentifier("1bad")); // first char not alpha/underscore
        assertTrue(com.landawn.abacus.jdbc.SqlIdentifierUtil.isSimpleSqlIdentifier("valid_name1")); // happy path
    }

    private static DataSource dataSourceReporting(final String productName) throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn(productName);
        when(metaData.getIdentifierQuoteString())
                .thenReturn(SqlIdentifierUtil.quoteString(com.landawn.abacus.query.SqlDialect.ProductInfo.of(productName, "1")));
        when(metaData.getDatabaseProductVersion()).thenReturn("1.0");
        return dataSource;
    }

    // ----------------------------------------------------------------------------------------------------
    // convertInsertSqlToUpdateSql — parse-error edge cases and the SQL tokenizer / parenthesis matcher.
    // ----------------------------------------------------------------------------------------------------

    private DataSource dataSourceReturningConnection() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection); // setUp() makes `connection` report MySQL 8.0
        return ds;
    }

    private static Connection connectionReporting(final String productName) throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn(productName);
        when(metaData.getIdentifierQuoteString()).thenReturn(SqlIdentifierUtil.quoteString(ProductInfo.of(productName, "1")));
        when(metaData.getDatabaseProductVersion()).thenReturn("1.0");
        return conn;
    }

    @Test
    void convertInsertSqlToUpdateSql_validatesBlankAndInsertIntoPrefixBeforeProductLookup() {
        final DataSource unusedDs = mock(DataSource.class);
        final Connection unusedConn = mock(Connection.class);

        for (final String invalidSql : Arrays.asList(null, "", "   ", "\t\n", "SELECT 1", "UPDATE t SET a = 1", "INSERT t(a) VALUES (1)", "INSERT INTO")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedDs, invalidSql));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedDs, invalidSql, "id = 1"));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedConn, invalidSql));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedConn, invalidSql, "id = 1"));
        }

        verifyNoInteractions(unusedDs, unusedConn);
    }

    @Test
    void convertInsertSqlToUpdateSql_connectionOverloadsConvertAndValidateConnection() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql((Connection) null, "INSERT INTO t(a) VALUES (1)")).getMessage().contains("conn"));

        assertEquals("UPDATE order_history SET id = 1, status = 'OPEN'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(id, status) VALUES (1, 'OPEN')"));
        assertEquals("UPDATE order_history SET status = 'CLOSED' WHERE id = 42",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(status) VALUES ('CLOSED')", "id = 42"));
        assertEquals("UPDATE order_history SET status = 'CLOSED'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(status) VALUES ('CLOSED')", "   "));
    }

    @Test
    void mysqlAndMariaDbExecutableCommentsInColumnListAreRejected() throws SQLException {
        for (final String product : List.of("MySQL", "MariaDB")) {
            when(databaseMetaData.getDatabaseProductName()).thenReturn(product);
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a /*!50000 , b */) VALUES (1)", null));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, /*M!100100 b, */ c) VALUES (1, 2)", null));
        }
    }

    @Test
    void arrayBodyHandlesOracleQLiteralsAndDialectDollarQuoteMode() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("Oracle");
        final String update = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (arr[q'(a'(b], 99)'], 2)", null);
        assertEquals("UPDATE t SET a = arr[q'(a'(b], 99)'], b = 2", update);

        final String h2Expr = "arr[$tag$ + '] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(h2Expr, 3, 0, 3, SqlCommentStyle.H2, false, -1, DollarQuoteMode.UNTAGGED_ONLY));

        final String nonDollarExpr = "arr[$price$ + '] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.MYSQL, false, -1, DollarQuoteMode.NONE));
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.HSQLDB, false, -1, DollarQuoteMode.NONE));

        final String oracleQExpr = "arr[q'(a'(b] ORDER BY id)']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(oracleQExpr, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));

        final String midIdentifierQ = "arr[seq'x] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(midIdentifierQ, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));
    }

    @Test
    void arraySubscriptsAfterSupplementaryUnicodeHashAndPositionalParamsWork() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        assertEquals("UPDATE t SET a = \uD801\uDC00['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (\uD801\uDC00['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = col\uD801\uDC00['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (col\uD801\uDC00['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = $1['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES ($1['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = #{arr}['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (#{arr}['a], b'], 2)", null));

        final String hashExpr = "#{arr}['] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(hashExpr, 6, 0, 6, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
    }

    @Nested
    class InsertConversionComments {

        private String convert(final String product, final String insertSql, final String where) throws SQLException {
            return JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connectionReporting(product), insertSql, where);
        }

        @Test
        void commentsBetweenColumnListValuesKeywordAndValueListAreSkipped() throws SQLException {
            assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) /* note */ VALUES /* tuple */ (1, 2)", "id = 3"));
            assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) -- note\nVALUES -- tuple\n(1, 2)", "id = 3"));
            assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("MySQL", "INSERT INTO t(a)\n# note\nVALUES(1)", "id = 3"));
            assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("H2", "INSERT INTO t(a) // note\nVALUES/**/(1)", "id = 3"));
        }

        @Test
        void trailingCommentsAreDroppedSoTheWhereClauseStaysOutsideThem() throws SQLException {
            assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) VALUES (1, 2) -- seed row", "id = 3"));
            assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) VALUES (1, 2); -- seed row\n", "id = 3"));
            assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("Oracle", "INSERT INTO t(a) VALUES (1) /* x */ ; /* y */", "id = 3"));
            assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("MySQL", "INSERT INTO t(a) VALUES (1); # seed row", "id = 3"));
        }

        @Test
        void sqlAfterTheTupleIsStillRejected() {
            assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1) /* x */ RETURNING a", null));
            assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1); -- x\nDELETE FROM t", null));
            assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1);;", null));
            assertThrows(IllegalArgumentException.class, () -> convert("MySQL", "INSERT INTO t(a) VALUES (1) /*!50000 ON DUPLICATE KEY UPDATE a = 2 */", null));
            assertThrows(IllegalArgumentException.class, () -> convert("MariaDB", "INSERT INTO t(a) /*M!100000 */ VALUES (1)", null));
            assertThrows(IllegalArgumentException.class, () -> convert("MySQL", "INSERT INTO t(a) VALUES (1) --x", null));

            final IllegalArgumentException unclosed = assertThrows(IllegalArgumentException.class,
                    () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1) /* x", null));
            assertTrue(unclosed.getMessage().contains("unclosed block comment"), unclosed.getMessage());
        }
    }

    @Nested
    class SnowflakeAndDuckDbConversion {

        private String convert(final String product, final String insert, final String where) throws SQLException {
            return JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting(product), insert, where);
        }

        @Test
        void snowflakeSlashCommentAfterTheLastValueKeepsItsLineFeedBeforeTheWhereClause() throws SQLException {
            assertEquals("UPDATE records SET a = 1, b = 2 // note\n WHERE id = 1",
                    convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 // note\n)", "id = 1"));
            assertEquals("UPDATE records SET a = 1, b = 2 // note\r\n WHERE id = 1",
                    convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 // note\r\n)", "id = 1"));
        }

        @Test
        void snowflakeSlashCommentHidesListDelimiters() throws SQLException {
            assertEquals("UPDATE records SET a = 1 // note, (still) comment\n, b = 2 WHERE id = 1",
                    convert("Snowflake", "INSERT INTO records(a, b) VALUES (1 // note, (still) comment\n, 2)", "id = 1"));
            assertEquals("UPDATE records SET a = 1, b = 2", convert("Snowflake", "INSERT INTO records(a // first, ) column\n, b) VALUES (1, 2)", null));
        }

        @ParameterizedTest
        @ValueSource(strings = { "--", "//" })
        void snowflakeLineCommentsContinueThroughABareCarriageReturn(final String marker) throws SQLException {
            assertEquals("UPDATE records SET a = 1 " + marker + " note\r ) ,\n, b = 2 WHERE id = 1",
                    convert("Snowflake", "INSERT INTO records(a, b) VALUES (1 " + marker + " note\r ) ,\n, 2)", "id = 1"));
            assertThrows(IllegalArgumentException.class, () -> convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 " + marker + " note\r)", "id = 1"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "PostgreSQL", "MySQL" })
        void doubleSlashRemainsAnOperatorOutsideH2AndSnowflake(final String product) throws SQLException {
            assertEquals("UPDATE records SET score = 10 // 2, id = 1 WHERE id = 1",
                    convert(product, "INSERT INTO records(score, id) VALUES (10 // 2, 1)", "id = 1"));
        }

        @Test
        void slashCommentDetectionDependsOnTheDialect() {
            final String sql = "a // b, c\r d\n e";
            assertTrue(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.SNOWFLAKE));
            assertTrue(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.H2));
            assertFalse(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.FLAT_BLOCKS));
            assertFalse(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.NESTED_BLOCKS));
            assertFalse(JdbcCodeGenerationUtil.startsSqlComment("a / b", 2, SqlCommentStyle.SNOWFLAKE));
            assertFalse(JdbcCodeGenerationUtil.startsSqlComment("a /", 2, SqlCommentStyle.SNOWFLAKE));

            assertEquals(sql.indexOf('\n'), JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.SNOWFLAKE, -1));
            assertEquals(sql.indexOf('\r'), JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.H2, -1));
            assertEquals(2, JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.FLAT_BLOCKS, -1));
            assertEquals("a // b".length(), JdbcCodeGenerationUtil.skipSqlComment("a // b", 2, SqlCommentStyle.SNOWFLAKE, -1));
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "Snowflake" })
        void arraysAndObjectsMustCloseInNestingOrder(final String product) throws SQLException {
            for (final String expression : List.of("{'x': [1, 2}]", "[{'x': 1]}", "{'k': fn(2})")) {
                assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(a) VALUES (" + expression + ")", null));
            }
            final String valid = "[{'x': fn('}', [1, 2])}]";
            assertEquals("UPDATE records SET a = " + valid, convert(product, "INSERT INTO records(a) VALUES (" + valid + ")", null));
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "Snowflake" })
        void structAndObjectLiteralsAreSingleValues(final String product) throws SQLException {
            for (final String literal : new String[] { "{'x': 1, 'y': 2}", "{'x': {'y': [1, 2], 'z': '}, ('}, 'w': (1)}", "{'a': '{', 'b': $$ }, $$}",
                    "{'k': 1 /* }, */, 'm': 2}" }) {
                assertEquals("UPDATE records SET s = " + literal + ", b = 3 WHERE id = 1",
                        convert(product, "INSERT INTO records(s, b) VALUES (" + literal + ", 3)", "id = 1"), literal);
            }
        }

        @Test
        void duckDbMapLiteralsAreSingleValues() throws SQLException {
            assertEquals("UPDATE records SET m = MAP {'k1': 1, 'k2': 2}, b = 3",
                    convert("DuckDB", "INSERT INTO records(m, b) VALUES (MAP {'k1': 1, 'k2': 2}, 3)", null));
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "Snowflake" })
        void bracesDoNotDisturbNamedParametersOrJdbcEscapes(final String product) throws SQLException {
            assertEquals("UPDATE records SET a = #{amount, jdbcType=BIGINT}, b = {fn CONCAT('x', 'y')}, c = {d '2024-01-02'}",
                    convert(product, "INSERT INTO records(a, b, c) VALUES (#{amount, jdbcType=BIGINT}, {fn CONCAT('x', 'y')}, {d '2024-01-02'})", null));
            assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(a, b) VALUES (}, 2)", null));
            assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(a, b) VALUES ({'x': 1, 2)", null));
        }

        @ParameterizedTest
        @ValueSource(strings = { "PostgreSQL", "H2", "MySQL" })
        void otherDatabasesAcceptJdbcEscapesButRejectTopLevelObjectFields(final String product) throws SQLException {
            assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(s, b) VALUES ({'x': 1, 'y': 2}, 3)", null));
            assertEquals("UPDATE records SET a = {fn CONCAT('x', 'y')}, b = 2",
                    convert(product, "INSERT INTO records(a, b) VALUES ({fn CONCAT('x', 'y')}, 2)", null));
        }

        @Test
        void sqliteNonAsciiNonWhitespaceInTargetAndDelimitedTableNames() throws SQLException {
            // Non-ASCII non-whitespace in SQLite target passes the non-ASCII space check and is rejected as non-simple identifier.
            assertThrows(IllegalArgumentException.class, () -> convert("SQLite", "INSERT INTO caf\u00E9 (id) VALUES (1)", null));
            // Delimited table names containing '(' are skipped by findColumnListOpeningParenthesis before table-name validation.
            assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO \"a(b)\" (id) VALUES (1)", null));
            assertThrows(IllegalArgumentException.class, () -> convert("MySQL", "INSERT INTO `a(b)` (id) VALUES (1)", null));
            assertThrows(IllegalArgumentException.class, () -> convert("Microsoft SQL Server", "INSERT INTO [a(b)] (id) VALUES (1)", null));
        }

        @Test
        void mayHaveEscapedEStringChecksBackslashQuoteAndEPrefix() {
            assertFalse(JdbcCodeGenerationUtil.mayHaveEscapedEString("SELECT 'plain'"));
            assertFalse(JdbcCodeGenerationUtil.mayHaveEscapedEString("SELECT 'a\\'b'"));
            assertTrue(JdbcCodeGenerationUtil.mayHaveEscapedEString("SELECT E'a\\'b'"));
            assertTrue(JdbcCodeGenerationUtil.mayHaveEscapedEString("SELECT e'a\\'b'"));
        }

        @Test
        void hsqlMultipleLineCommentsAndCrLfWithCarriageReturnInWhere() throws SQLException {
            // Line comment terminated by \r\n (not bare \n) when WHERE has \r.
            assertEquals("UPDATE records SET a = 1 -- note\r\n WHERE id = 1\r",
                    convert("HSQL Database Engine", "INSERT INTO records(a) VALUES (1 -- note\r\n)", "id = 1\r"));
            // Two bare-\n line comments in the same value expression reuse the rewritten StringBuilder.
            assertEquals("UPDATE records SET a = 1 -- c1\r\n + 2 -- c2\r\n WHERE id = 1\r",
                    convert("HSQL Database Engine", "INSERT INTO records(a) VALUES (1 -- c1\n + 2 -- c2\n)", "id = 1\r"));
        }

        @Test
        void dollarAtEndOfSqlThrowsUnclosedParenthesis() throws SQLException {
            assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO records(a) VALUES ($", null));
        }

        @Test
        void arrayExpressionSubscriptAndBalancedBodyEdgeCases() {
            // All valid subscript receiver endings: ')', ']', '"', '`', and '#{...}'.
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("f()[0]", 3, 0, 3, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("a[0][1]", 4, 0, 4, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("\"a\"[0]", 3, 0, 3, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("`a`[0]", 3, 0, 3, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("#{arr}[0]", 6, 0, 6, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            // '}' that does not begin with '#{' is not a valid array subscript receiver.
            assertFalse(JdbcCodeGenerationUtil.startsArrayExpression("{1}[0]", 3, 0, 3, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            // '#' not followed by '{' inside array body.
            assertTrue(JdbcCodeGenerationUtil.startsArrayExpression("arr[a # b]", 3, 0, 3, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
            // Unterminated Oracle q-literal inside inferred subscript fails balance check.
            assertFalse(JdbcCodeGenerationUtil.startsArrayExpression("arr[q'[unclosed]", 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));
        }

        @Test
        void dollarQuoteModeAndSkipDollarQuotedStringEdgeCases() {
            assertEquals(DollarQuoteMode.FULL, DollarQuoteMode.of(null));
            assertEquals(DollarQuoteMode.FULL, DollarQuoteMode.of(new ProductInfo("PostgreSQL", "16")));
            assertEquals(DollarQuoteMode.FULL, DollarQuoteMode.of(new ProductInfo("DuckDB", "1.0")));
            assertEquals(DollarQuoteMode.FULL, DollarQuoteMode.of(new ProductInfo("CockroachDB", "23")));
            assertEquals(DollarQuoteMode.UNTAGGED_ONLY, DollarQuoteMode.of(new ProductInfo("H2", "2.2")));
            assertEquals(DollarQuoteMode.UNTAGGED_ONLY, DollarQuoteMode.of(new ProductInfo("Snowflake", "8")));
            assertEquals(DollarQuoteMode.NONE, DollarQuoteMode.of(new ProductInfo("MySQL", "8.0")));

            assertEquals(0, JdbcCodeGenerationUtil.skipDollarQuotedString("$$x$$", 0, DollarQuoteMode.NONE, SqlCommentStyle.MYSQL));
            assertEquals(5, JdbcCodeGenerationUtil.skipDollarQuotedString("$$x$$", 0, DollarQuoteMode.UNTAGGED_ONLY, SqlCommentStyle.H2));
            assertEquals(0, JdbcCodeGenerationUtil.skipDollarQuotedString("$", 0, DollarQuoteMode.FULL, SqlCommentStyle.NESTED_BLOCKS));
            assertEquals(1, JdbcCodeGenerationUtil.skipDollarQuotedString("$$$x$$", 1, DollarQuoteMode.FULL, SqlCommentStyle.NESTED_BLOCKS));
            assertEquals(1, JdbcCodeGenerationUtil.skipDollarQuotedString("a$$x$$", 1, DollarQuoteMode.FULL, SqlCommentStyle.NESTED_BLOCKS));
            assertEquals(6, JdbcCodeGenerationUtil.skipDollarQuotedString(" $$x$$", 1, DollarQuoteMode.FULL, SqlCommentStyle.NESTED_BLOCKS));
            assertEquals(1, JdbcCodeGenerationUtil.skipDollarQuotedString("a$$x$$", 1, DollarQuoteMode.UNTAGGED_ONLY, SqlCommentStyle.H2));
            assertEquals(6, JdbcCodeGenerationUtil.skipDollarQuotedString(" $$x$$", 1, DollarQuoteMode.UNTAGGED_ONLY, SqlCommentStyle.H2));
        }

        @Test
        void skipSqliteParameterEdgeCases() {
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("#", 0));
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("#/", 0));
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("#5", 0));
            assertEquals(2, JdbcCodeGenerationUtil.skipSqliteParameter("#a", 0));
            assertEquals(2, JdbcCodeGenerationUtil.skipSqliteParameter(":a:b", 0));
            assertEquals(5, JdbcCodeGenerationUtil.skipSqliteParameter(":a::b", 0));
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("$a(unclosed", 0));
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("$a(x y)", 0));
            assertEquals(0, JdbcCodeGenerationUtil.skipSqliteParameter("$a(x\ty)", 0));
            assertEquals(7, JdbcCodeGenerationUtil.skipSqliteParameter("$a(x\u0001y)", 0));
            assertEquals(7, JdbcCodeGenerationUtil.skipSqliteParameter("$a(x\u000Ey)", 0));
        }

        @Test
        void sqlCommentStyleOfNullAndHashParameterEdgeCases() {
            assertEquals(SqlCommentStyle.FLAT_BLOCKS, SqlCommentStyle.of(null));
            assertFalse(JdbcCodeGenerationUtil.startsSqlComment("#{  ", 0, SqlCommentStyle.MYSQL));
            assertTrue(JdbcCodeGenerationUtil.startsSqlComment("#{  }", 0, SqlCommentStyle.MYSQL));

            assertEquals(5, JdbcCodeGenerationUtil.findHashParameterEnd("#{a#b}", 0));
            assertEquals(7, JdbcCodeGenerationUtil.findHashParameterEnd("#{a'b'c}", 0));
            assertEquals(7, JdbcCodeGenerationUtil.findHashParameterEnd("#{a\"b\"c}", 0));
            assertEquals(7, JdbcCodeGenerationUtil.findHashParameterEnd("#{a`b`c}", 0));
        }
    }
}
