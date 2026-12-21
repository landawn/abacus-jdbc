package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

public class SqlIdentifierUtilTest extends TestBase {

    private static final ProductInfo MYSQL = ProductInfo.of("MySQL", "8.0");
    private static final ProductInfo MARIADB = ProductInfo.of("MariaDB", "10.6");
    private static final ProductInfo POSTGRES = ProductInfo.of("PostgreSQL", "16");

    @Test
    void simpleIdentifiersPassThroughWithoutSplittingOrJoining() {
        final String name = "owner_id";
        assertSame(name, SqlIdentifierUtil.renderTableNameWithQuote(name, "\""));
        assertSame(name, SqlIdentifierUtil.renderColumnNameWithQuote(name, "\""));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableNameWithQuote("OrDeR", "\""));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnNameWithQuote("wHeRe", "\""));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnNameWithQuote("db.owner_id", "\""));
    }

    @Test
    void metadataCatalog_onlyAdjustsCaseForH2WithoutUpperCaseFolding() throws SQLException {
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.storesUpperCaseIdentifiers()).thenReturn(false);
        assertEquals("app", SqlIdentifierUtil.metadataCatalog(metadata, "APP", "app"));

        when(metadata.storesUpperCaseIdentifiers()).thenReturn(true);
        assertEquals("APP", SqlIdentifierUtil.metadataCatalog(metadata, "APP", "app"));

        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(metadata.storesUpperCaseIdentifiers()).thenReturn(false);
        assertEquals("APP", SqlIdentifierUtil.metadataCatalog(metadata, "APP", "app"));
        verify(metadata, times(2)).storesUpperCaseIdentifiers();
    }

    @Test
    public void testQuoteString_StandardAndMySqlFallbacks() {
        assertEquals("\"", SqlIdentifierUtil.quoteString(null));
        assertEquals("\"", SqlIdentifierUtil.quoteString(POSTGRES));
        assertEquals("`", SqlIdentifierUtil.quoteString(MYSQL));
        assertEquals("`", SqlIdentifierUtil.quoteString(MARIADB));
    }

    @Test
    public void testQuoteString_ConnectionSkipsMetadataWhenQuotingIsDisabled() {
        final Connection conn = mock(Connection.class);

        for (final ProductInfo product : new ProductInfo[] { null, MYSQL, MARIADB, POSTGRES, ProductInfo.of("OtherDB", "1"),
                ProductInfo.of("Microsoft SQL Server", "1"), ProductInfo.of("Adaptive Server Enterprise", "1"), ProductInfo.of("SAP ASE", "1"),
                ProductInfo.of("ASE", "1") }) {
            assertNull(SqlIdentifierUtil.quoteString(conn, product));
        }

        verifyNoInteractions(conn);
    }

    // Characterize the quoting helpers independently of the disabled production policy.
    @Test
    void quoteString_quotingEnabled_usesBracketDialectOrDriverMetadata() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final SQLException failure = new SQLException("quotes unavailable");
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getIdentifierQuoteString()).thenReturn(" ` ", " ").thenThrow(failure);

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            assertEquals("[", SqlIdentifierUtil.quoteString(conn, ProductInfo.of("Microsoft SQL Server", "1")));
            verifyNoInteractions(conn, metadata);
            assertEquals("`", SqlIdentifierUtil.quoteString(conn, MYSQL));
            assertNull(SqlIdentifierUtil.quoteString(conn, POSTGRES));
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> SqlIdentifierUtil.quoteString(conn, null)).getCause());
            verify(metadata, times(3)).getIdentifierQuoteString();
        }
    }

    @Test
    void renderIdentifiers_quotingEnabled_preservesLiteralPartsAndEscapesDriverDelimiter() {
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            assertEquals("records", SqlIdentifierUtil.renderTableNameWithQuote("records", "\""));
            assertEquals("\"MixedCase\"", SqlIdentifierUtil.renderTableNameWithQuote("`MixedCase`", "\""));
            assertEquals("db.main.[order]]items]", SqlIdentifierUtil.renderTableNameWithQuote("db.main.\"order]items\"", "["));
            assertEquals("\"db.with.dot\".records", SqlIdentifierUtil.renderTableNameWithQuote("`db.with.dot`.records", "\""));
            assertEquals("owner_id", SqlIdentifierUtil.renderColumnNameWithQuote(" owner_id ", "\""));
            assertEquals("`a``b`", SqlIdentifierUtil.renderColumnNameWithQuote("\"a`b\"", "`"));
            assertEquals("owner_id", SqlIdentifierUtil.checkColumnName("owner_id", MYSQL, false));
            assertEquals("`owner_id`", SqlIdentifierUtil.checkColumnName("owner_id", MYSQL, true));
            assertEquals("records", SqlIdentifierUtil.renderStoredIdentifier("records", null));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("order items", null));
        }
    }

    @Test
    void renderIdentifiers_quotingEnabled_quotesOnlyReservedOrDelimitedParts() {
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            SqlIdentifierUtil.checkExplicitDelimiters("records", true);
            assertEquals("records", SqlIdentifierUtil.renderTableName(" records ", MYSQL));
            assertEquals("`OrDeR`", SqlIdentifierUtil.renderTableName("OrDeR", MYSQL));
            assertEquals("archive.`OrDeR`", SqlIdentifierUtil.renderTableName("archive.OrDeR", MYSQL));
            assertEquals("`OrDeR`", SqlIdentifierUtil.renderColumnNameWithQuote("OrDeR", "`"));
            assertEquals("`OrDeR`", SqlIdentifierUtil.checkColumnName("OrDeR", MYSQL, false));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("ORDER", null, 1));
        }
    }

    @Test
    public void testQuoteString_NonAnsiDialectFallbacksAndBracketEscaping() {
        for (final String product : java.util.List.of("Spark SQL", "Databricks", "Apache Hive", "Google BigQuery")) {
            assertEquals("`", SqlIdentifierUtil.quoteString(ProductInfo.of(product, "1")));
        }
        for (final String product : java.util.List.of("Microsoft SQL Server", "Adaptive Server Enterprise", "SAP ASE", "ASE")) {
            final ProductInfo info = ProductInfo.of(product, "1");
            assertEquals("[", SqlIdentifierUtil.quoteString(info));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("\"a]b\"", info));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("\"a[b\"", info));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("\"s\".\"a]b\"", info));
        }
    }

    @Test
    public void testQuoteIdentifier_DoublesEmbeddedQuoteCharacterOnly() {
        assertEquals("\"a\"\"b\"", SqlIdentifierUtil.quoteIdentifier("a\"b", "\""));
        assertEquals("`a``b`", SqlIdentifierUtil.quoteIdentifier("a`b", "`"));
        // The other dialect's quote character is not an escape target.
        assertEquals("`a\"b`", SqlIdentifierUtil.quoteIdentifier("a\"b", "`"));
        assertEquals("\"\"", SqlIdentifierUtil.quoteIdentifier("", "\""));
        assertEquals("[a]]b]", SqlIdentifierUtil.quoteIdentifier("a]b", "["));
        assertEquals("[a[b]", SqlIdentifierUtil.quoteIdentifier("a[b", "["));
    }

    @Test
    public void testIsSimpleSqlIdentifier_Boundaries() {
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier(null));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier(""));
        assertTrue(SqlIdentifierUtil.isSimpleSqlIdentifier("_"));
        assertTrue(SqlIdentifierUtil.isSimpleSqlIdentifier("_a1"));
        assertTrue(SqlIdentifierUtil.isSimpleSqlIdentifier("Users9"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier("1a"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier("a-b"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier("a b"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier(" a"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier("a.b"));
        assertFalse(SqlIdentifierUtil.isSimpleSqlIdentifier("café"));
    }

    @Test
    public void testDelimiterPredicates() {
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier(" \"a\" "));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("`a`"));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("[a]"));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("\"\""));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("\"a\"\"b\""));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("\"a\"\"\""));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("[a]]b]"));
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier("[a[b]"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("\""));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("\"a"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("[a\""));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("\"\"\""));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("\"a\".\"b\""));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("`a`.`b`"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("[a].[b]"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("[a]b]"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier("a"));
        assertFalse(SqlIdentifierUtil.isDelimitedIdentifier(null));
    }

    @Test
    public void testStripIdentifierDelimiters() {
        assertEquals("a", SqlIdentifierUtil.stripIdentifierDelimiters(" \"a\" "));
        assertEquals("a", SqlIdentifierUtil.stripIdentifierDelimiters("`a`"));
        assertEquals("a", SqlIdentifierUtil.stripIdentifierDelimiters("[a]"));
        assertEquals("a\"", SqlIdentifierUtil.stripIdentifierDelimiters("\"a\"\"\""));
        assertEquals("a\"b", SqlIdentifierUtil.stripIdentifierDelimiters("\"a\"\"b\""));
        assertEquals("a`b", SqlIdentifierUtil.stripIdentifierDelimiters("`a``b`"));
        assertEquals("a]b", SqlIdentifierUtil.stripIdentifierDelimiters("[a]]b]"));
        assertEquals("a[b", SqlIdentifierUtil.stripIdentifierDelimiters("[a[b]"));
        assertEquals("plain", SqlIdentifierUtil.stripIdentifierDelimiters("  plain "));
        assertEquals("", SqlIdentifierUtil.stripIdentifierDelimiters("\"\""));
        assertEquals("", SqlIdentifierUtil.stripIdentifierDelimiters(null));
        // Mismatched or multi-part/malformed delimiters are left untouched.
        assertEquals("\"a]", SqlIdentifierUtil.stripIdentifierDelimiters("\"a]"));
        assertEquals("\"\"\"", SqlIdentifierUtil.stripIdentifierDelimiters("\"\"\""));
        assertEquals("\"a\".\"b\"", SqlIdentifierUtil.stripIdentifierDelimiters("\"a\".\"b\""));
        assertEquals("[a].[b]", SqlIdentifierUtil.stripIdentifierDelimiters("[a].[b]"));
        assertEquals("[a]b]", SqlIdentifierUtil.stripIdentifierDelimiters("[a]b]"));
    }

    @Test
    void quotedNamesAndCaseFoldingAreLocalToEachLookup() throws SQLException {
        final String sqlName = " \u2003[cat..]]log] . straße . \"a\"\"b\" ";
        final SqlIdentifierUtil.QualifiedName name = SqlIdentifierUtil.parseQualifiedName(sqlName, "name");
        final SqlIdentifierUtil.QualifiedName other = SqlIdentifierUtil.parseQualifiedName(sqlName, "name");
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.storesUpperCaseIdentifiers()).thenReturn(true);

        assertTrue(name.foldUnquotedParts(metadata));
        assertArrayEquals(new String[] { "cat..]log", "STRASSE", "a\"b" }, name.parts());
        assertArrayEquals(new boolean[] { true, true, true }, name.exact());
        assertFalse(name.foldUnquotedParts(metadata));
        assertFalse(name.foldUnquotedParts(0));
        // The int overload documents returning storageCase != 0 even when every part is already exact.
        assertTrue(name.foldUnquotedParts(1));
        verify(metadata).storesUpperCaseIdentifiers();
        assertArrayEquals(new String[] { "cat..]log", "straße", "a\"b" }, other.parts());
        assertArrayEquals(new boolean[] { true, false, true }, other.exact());
    }

    @Test
    public void testExplicitlyDelimitedIdentifierParts() {
        assertArrayEquals(new boolean[] { false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("users", 1));
        assertArrayEquals(new boolean[] { true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(" \"users\" ", 1));
        assertArrayEquals(new boolean[] { true, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("\"s.x\".t", 2));
        assertArrayEquals(new boolean[] { false, true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("a . \"b\"\"c\"", 2));
        assertArrayEquals(new boolean[] { true, true, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("[s]].x].[t].c", 3));
        // A quote that does not open a part is not a delimiter.
        assertArrayEquals(new boolean[] { false, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("a\"b.c", 2));
        // partCount smaller/larger than the actual number of parts never throws.
        assertArrayEquals(new boolean[] { true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("\"a\".b", 1));
        assertArrayEquals(new boolean[] { false, true, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("a.\"b\"", 3));
        assertArrayEquals(new boolean[] { true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("[a].b.c", 1));
        assertArrayEquals(new boolean[0], SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(null, 0));
        assertThrows(NegativeArraySizeException.class, () -> SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("a", -1));
    }

    @Test
    public void testRenderTableName() {
        assertEquals("users", SqlIdentifierUtil.renderTableName(" users ", null));
        assertEquals("schema.users", SqlIdentifierUtil.renderTableName("schema.users", POSTGRES));
        for (final String table : java.util.List.of("\"Schema\".users", "my table", "[dbo].[my table]", "a.\"b\"\"c\"", "`a\"b`", "\"s.x\".t")) {
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName(table, null));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName(table, MYSQL));
        }
        assertEquals("c.s.t", SqlIdentifierUtil.renderTableName("c . s . t", null));

        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName(null, null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("  ", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("a.b.c.d", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("a..b", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("\"a", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("\"a\"b", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("\"\"", null));
    }

    @Test
    public void testRenderColumnName() {
        assertEquals("first_name", SqlIdentifierUtil.renderColumnName("first_name", null));
        for (final String column : java.util.List.of("\"first_name\"", "[Name]", "`Name`", "first name", "a\"b", " [a.b] ")) {
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName(column, null));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName(column, MYSQL));
        }

        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName(null, null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName(" ", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("a.b", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("\"a\"b", null));
    }

    @Test
    public void testCheckColumnName() {
        assertEquals("Name", SqlIdentifierUtil.checkColumnName("Name", null, false));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName("Name", null, true));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName("Name", MYSQL, true));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName("my col", null, false));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName("a`b", MYSQL, false));

        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName(null, null, false));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.checkColumnName("  ", null, true));
    }

    @Test
    public void disabledPolicyCannotBeBypassedBySupplyingADelimiter() {
        assertFalse(SqlIdentifierUtil.isIdentifierQuotingEnabled());
        for (final String quote : java.util.List.of("\"", "`", "[")) {
            assertEquals("catalog.schema.table_name", SqlIdentifierUtil.renderTableNameWithQuote("catalog.schema.table_name", quote));
            assertEquals("column_name", SqlIdentifierUtil.renderColumnNameWithQuote("column_name", quote));
            assertEquals("COLUMN_NAME", SqlIdentifierUtil.renderStoredIdentifier("COLUMN_NAME", quote));
            for (final String name : java.util.List.of("user", "ORDER", "Current_User", "current_timestamp", "a.b", "a b", "a]b", "1column")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> SqlIdentifierUtil.renderStoredIdentifier(name, quote));
                assertTrue(failure.getMessage().contains("Identifier quoting is disabled"));
            }
        }
    }

    @Test
    public void delimiterAfterLeadingControlCharacterIsStillExplicit() {
        // splitQualifiedSqlIdentifier trims with String.trim(), which also drops control characters such as U+0001,
        // and then decodes the delimited part; the delimiter scan must see the same delimiter instead of the control character.
        assertArrayEquals(new boolean[] { true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("\u0001[MyTable]", 1));
        assertArrayEquals(new boolean[] { true, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("\u0001  \"S\".t", 2));

        for (final String table : java.util.List.of("\u0001[MyTable]", "\u0001\"MyTable\"", "\u0001`MyTable`", "\u0001\"S\".t")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName(table, null));
            assertTrue(failure.getMessage().contains("Identifier quoting is disabled"), failure.getMessage());
        }

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> SqlIdentifierUtil.renderColumnName("\u0001\"MyCol\"", null));
        assertTrue(failure.getMessage().contains("Identifier quoting is disabled"), failure.getMessage());

        // A control character the parser keeps (not at the start) still makes the part non-delimited and invalid.
        assertArrayEquals(new boolean[] { false, false }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("a.\u0001[b]", 2));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("a.\u0001[b]", null));
        assertEquals("users", SqlIdentifierUtil.renderTableName("\u0001users", null));
    }

    @Test
    public void bareExpressionNamesRequireQuotingRegardlessOfCase() {
        for (final String name : java.util.List.of("ROWNUM", "rownum", "RowNum", "CURRENT_PATH", "current_path", "Current_Path", "UNKNOWN", "Unknown",
                "_ROWID_", "_rowid_")) {
            assertFalse(SqlIdentifierUtil.isUnquotedIdentifier(name), name);
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier(name, null), name);
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName(name, null), name);
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableName("schema_name." + name, null), name);
        }

        assertTrue(SqlIdentifierUtil.isUnquotedIdentifier("rownum_value"));
        assertTrue(SqlIdentifierUtil.isUnquotedIdentifier("current_path_value"));
        assertTrue(SqlIdentifierUtil.isUnquotedIdentifier("a"));
        assertTrue(SqlIdentifierUtil.isUnquotedIdentifier("very_long_column_name_exceeding_max_keyword_length"));
        assertFalse(SqlIdentifierUtil.isUnquotedIdentifier("as"));
        assertFalse(SqlIdentifierUtil.isUnquotedIdentifier("AS"));
        assertFalse(SqlIdentifierUtil.isUnquotedIdentifier("Current_Timestamp"));
    }

    @Test
    public void storedNamesMustRetainTheirIdentityWithoutQuotes() {
        assertEquals("COLUMN_NAME", SqlIdentifierUtil.renderStoredIdentifier("COLUMN_NAME", "\"", 1));
        assertEquals("column_name", SqlIdentifierUtil.renderStoredIdentifier("column_name", "`", -1));
        assertEquals("MixedCase", SqlIdentifierUtil.renderStoredIdentifier("MixedCase", "[", 0));
        final IllegalArgumentException disabledFailure = assertThrows(IllegalArgumentException.class,
                () -> SqlIdentifierUtil.renderStoredIdentifier("MixedCase", "\"", 1));
        assertTrue(disabledFailure.getMessage().contains("Identifier quoting is disabled"), disabledFailure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("MixedCase", "\"", -1));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("a.b", "\"", 0));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("USER", "\"", 1));

        // Even when quoting is enabled, a null quote (database does not support quoting) must still enforce
        // unquotedIdentifierCase instead of silently rendering an identifier that folds to a different stored case.
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            assertEquals("[Mixed]]Case]", SqlIdentifierUtil.renderStoredIdentifier("Mixed]Case", "[", 1));
            assertEquals("COLUMN_NAME", SqlIdentifierUtil.renderStoredIdentifier("COLUMN_NAME", null, 1));
            assertEquals("column_name", SqlIdentifierUtil.renderStoredIdentifier("column_name", null, -1));
            assertEquals("MixedCase", SqlIdentifierUtil.renderStoredIdentifier("MixedCase", null, 0));

            final IllegalArgumentException upperFailure = assertThrows(IllegalArgumentException.class,
                    () -> SqlIdentifierUtil.renderStoredIdentifier("MixedCase", null, 1));
            assertTrue(upperFailure.getMessage().contains("Database does not support quoting identifier"), upperFailure.getMessage());

            final IllegalArgumentException lowerFailure = assertThrows(IllegalArgumentException.class,
                    () -> SqlIdentifierUtil.renderStoredIdentifier("MixedCase", null, -1));
            assertTrue(lowerFailure.getMessage().contains("Database does not support quoting identifier"), lowerFailure.getMessage());

            // Blank quote strings (such as JDBC's " " sentinel) are treated as unsupported quoting.
            assertEquals("COLUMN_NAME", SqlIdentifierUtil.renderStoredIdentifier("COLUMN_NAME", " ", 1));
            assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderStoredIdentifier("MixedCase", " ", 1));

            // Explicit delimiters must never be silently dropped when quoting is unsupported (null or blank quote).
            for (final String noQuote : java.util.Arrays.asList(null, " ")) {
                assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderTableNameWithQuote("\"MixedCase\"", noQuote));
                assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnNameWithQuote("\"MixedCase\"", noQuote));
            }
        }
    }

    @Test
    public void isDelimitedIdentifierAndStripIdentifierDelimitersAgreeOnControlCharacters() {
        final String controlPrefixed = "\u0001\"my_col\"\u0002";
        assertTrue(SqlIdentifierUtil.isDelimitedIdentifier(controlPrefixed));
        assertEquals("my_col", SqlIdentifierUtil.stripIdentifierDelimiters(controlPrefixed));
        assertArrayEquals(new boolean[] { false, false }, SqlIdentifierUtil.parseQualifiedName("a.\u0001[b]", "tableName").exact());
    }

    @ParameterizedTest(name = "identifier={0}, quote={1}, invalid parameter={2}")
    @MethodSource("invalidQuoteArguments")
    void quoteIdentifier_invalidArgument_reportsParameter(final String identifier, final String quote, final String parameter) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.quoteIdentifier(identifier, quote));
        assertTrue(failure.getMessage().contains(parameter), failure.getMessage());
    }

    // The keyword-length pre-check bounds were hard-coded (2 and 17): a keyword added later outside them would have been
    // silently accepted as an unquoted identifier. They are now derived from the keyword set.
    @Test
    public void testUnquotedKeywordLengthBoundsMatchTheKeywordSet() throws Exception {
        final java.lang.reflect.Field keywordsField = SqlIdentifierUtil.class.getDeclaredField("UNQUOTED_KEYWORDS");
        final java.lang.reflect.Field minField = SqlIdentifierUtil.class.getDeclaredField("MIN_UNQUOTED_KEYWORD_LENGTH");
        final java.lang.reflect.Field maxField = SqlIdentifierUtil.class.getDeclaredField("MAX_UNQUOTED_KEYWORD_LENGTH");
        keywordsField.setAccessible(true);
        minField.setAccessible(true);
        maxField.setAccessible(true);

        @SuppressWarnings("unchecked")
        final java.util.Set<String> keywords = (java.util.Set<String>) keywordsField.get(null);

        assertEquals(keywords.stream().mapToInt(String::length).min().orElseThrow(), minField.getInt(null));
        assertEquals(keywords.stream().mapToInt(String::length).max().orElseThrow(), maxField.getInt(null));

        for (final String keyword : keywords) {
            assertFalse(SqlIdentifierUtil.isUnquotedIdentifier(keyword), keyword);
            assertFalse(SqlIdentifierUtil.isUnquotedIdentifier(keyword.toLowerCase(java.util.Locale.ROOT)), keyword);
        }
    }

    private static java.util.stream.Stream<Arguments> invalidQuoteArguments() {
        return java.util.stream.Stream.of(Arguments.of(null, "\"", "identifier"), Arguments.of("name", null, "quote"), Arguments.of("name", "", "quote"),
                Arguments.of("name", " ", "quote"), Arguments.of("name", "\t", "quote"));
    }
}
