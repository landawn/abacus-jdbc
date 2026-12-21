package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.DaoSqlLiterals.LiteralContext;
import com.landawn.abacus.jdbc.DaoSqlLiterals.StringChain;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.query.ParsedSql;

/** Direct tests of the literal rewrites that keep dialect-specific strings intact for the builder and named parser. */
class DaoSqlLiteralsTest extends TestBase {

    // Renders the statement the way the scanner does: original text up to the prefix, the rewrite, then the rest.
    private static String render(final StringChain chain, final String sql, final LiteralContext context) {
        final StringBuilder result = new StringBuilder(sql.substring(0, chain.prefixStart()));
        chain.appendTo(result, sql, context);
        return result.append(sql, chain.end() + 1, sql.length()).toString();
    }

    private static String h2(final String sql) {
        return chain(sql, SqlCommentStyle.H2);
    }

    private static String chain(final String sql, final SqlCommentStyle style) {
        final StringChain chain = DaoSqlLiterals.stringChain(sql, firstLiteral(sql), false, style, style.lastHsqlCarriageReturn(sql));
        return chain == null ? null : render(chain, sql, LiteralContext.PREDICATE);
    }

    private static int firstLiteral(final String sql) {
        final int underscore = sql.indexOf('_');
        final int quote = sql.indexOf('\'');
        return underscore >= 0 && (quote < 0 || underscore < quote) ? underscore : quote;
    }

    private static String postgres(final String sql, final SqlCommentStyle style, final boolean column) {
        final int quote = sql.indexOf('\'');
        final int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, quote, style);
        final StringChain chain = DaoSqlLiterals.continuedString(sql, quote, closing, column, style);
        return chain == null ? null : render(chain, sql, column ? LiteralContext.COLUMN : LiteralContext.PREDICATE);
    }

    private static String quoted(final String sql, final SqlCommentStyle style) {
        final int start = sql.indexOf('=') + 2;
        final StringBuilder result = new StringBuilder(sql.substring(0, start));
        DaoSqlLiterals.appendQuotedLiteral(result, sql, start, sql.length(), style);
        return result.toString();
    }

    @Test
    void h2ChainsJoinAcrossWhitespaceAndSlashCommentsBeforeDecoding() {
        // Joining removes the only backslash before a quote, so the plain string stays valid as a typed literal.
        assertEquals("x = 'a\\b' AND y = :y", h2("x = 'a\\' /* c */ 'b' AND y = :y"));
        assertEquals("x = E'ab\\\\' AND y = :y", h2("x = 'a' \t'b\\' AND y = :y"));
        // An E string already decodes pairs, including a pair split across two segments.
        assertEquals("x = E'a\\\\c'", h2("x = E'a\\' '\\c'"));
        assertNull(h2("x = 'a' 'b'"));
        assertNull(h2("x = 'a\\\\' 'b'"));
        // A prefix other than E, N or a keyword belongs to its own grammar.
        assertNull(h2("x = X'41\\'"));
        // H2 reads N'...' like a plain string.
        assertEquals("x = 'a\\b'", h2("x = N'a\\' 'b'"));
    }

    @Test
    void h2SeparatesOnlyTheSegmentsItWouldJoin() {
        // H2 rejects a dash comment or a nonbreaking space between two segments. Joining them would hide the error.
        assertThrows(IllegalArgumentException.class, () -> h2("x = 'a\\' -- c\n'b'"));
        assertThrows(IllegalArgumentException.class, () -> h2("x = 'a\\'\u00a0'b'"));
        assertTrue(DaoSqlLiterals.maySplitH2Strings("x = 'a' -- c\n'b'"));
        assertTrue(DaoSqlLiterals.maySplitH2Strings("x = 'a'\u202f'b'"));
        assertFalse(DaoSqlLiterals.maySplitH2Strings("x = 1 -- c\n"));
        assertEquals(-1, DaoSqlLiterals.afterString("'a'\u2007'b'", 2, false, SqlCommentStyle.H2, -1));
        assertEquals(9, DaoSqlLiterals.afterString("'a' /**/ 'b'", 2, false, SqlCommentStyle.H2, -1));
    }

    @Test
    void hsqldbCharacterSetIntroducersAreRewrittenWithTheirLiteral() {
        assertEquals("x = REPLACE(_UTF16'a\\\\', '\\\\', CHAR(92))", chain("x = _UTF16 /* c */ 'a\\'", SqlCommentStyle.HSQLDB));
        assertEquals("x = REPLACE(_PUBLIC.UTF8'a\\\\b', '\\\\', CHAR(92))", chain("x = _PUBLIC.UTF8 'a\\' 'b'", SqlCommentStyle.HSQLDB));
        // An introducer must be followed by a plain string.
        assertNull(chain("x = _UTF16 + 1", SqlCommentStyle.HSQLDB));
        // HSQLDB has no E strings, so a lone backslash becomes a Unicode string instead.
        assertEquals("x = u&'a\\\\'", chain("x = 'a\\'", SqlCommentStyle.HSQLDB));
    }

    @Test
    void hsqldbAndH2WhitespaceFollowTheirOwnLexers() {
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u0085', SqlCommentStyle.HSQLDB));
        assertFalse(DaoSqlLiterals.isSqlWhitespace('\u001c', SqlCommentStyle.HSQLDB));
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u001c', SqlCommentStyle.H2));
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u00a0', SqlCommentStyle.H2));
        assertFalse(DaoSqlLiterals.isSqlWhitespace('\u00a0', SqlCommentStyle.NESTED_BLOCKS));
    }

    @Test
    void unicodeStringsEncodeBackslashesWithTheirEscapeCharacter() {
        assertEquals("x = U&'a!005C' UESCAPE '!'", h2("x = U&'a\\' UESCAPE '!'"));
        assertEquals("x = U&'!!!005C' UESCAPE '!'", h2("x = U&'!!\\' UESCAPE '!'"));
        assertEquals("x = U&'a!0041!005Cb' UESCAPE '!' AND y = :y", h2("x = U&'a!0041\\' 'b' UESCAPE '!' AND y = :y"));
        // The explicit default escape is itself a backslash before a quote. It can be omitted.
        assertEquals("x = U&'a'", h2("x = U&'a' UESCAPE '\\'"));
        // A column keeps the builder's case for both U& and UESCAPE.
        final String column = "U&'a\\' UESCAPE '!'";
        final StringChain chain = DaoSqlLiterals.stringChain(column, 2, true, SqlCommentStyle.H2, -1);
        assertNotNull(chain);
        assertEquals("u&'a!005C' uescape '!'", render(chain, column, LiteralContext.COLUMN));
        assertEquals("U&'a!005C' UESCAPE '!'", render(chain, column, LiteralContext.UPPER_COLUMN));
    }

    @ParameterizedTest
    @ValueSource(strings = { "H2", "HSQLDB" })
    void unicodeStringsWithALoneEscapeBeforeABackslashStayInvalid(final String style) {
        final SqlCommentStyle comments = SqlCommentStyle.valueOf(style);
        // The database rejects these. Encoding the backslash would complete the dangling escape and run the statement.
        assertNull(chain("x = U&'!\\' UESCAPE '!'", comments));
        assertNull(chain("x = U&'!' '\\' UESCAPE '!'", comments));
        assertNull(chain("x = U&'a!!!\\' UESCAPE '!'", comments));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "x = 'a\\'|4", "x = 'a\\''b'|4", "x = N'a\\'|4", "x THEN'a\\'|6", "x ILIKE'a\\'|7",
            "x REGEXP'a\\'|8", "x SIMILAR TO'a\\'|12", "x = 'a\\\\'|-1", "x = 'a\\\\\\'|4", "x = E'a\\'|-1", "x = X'a\\'|-1", "x = U&'a\\'|-1",
            "x = JSON'a\\'|-1" })
    void standardStringsNeedARewriteOnlyAfterAnOddBackslashRun(final String sql, final int expected) {
        // Pattern operators such as ILIKE, REGEXP and SIMILAR TO can touch the quote without being a prefix.
        final int quote = sql.indexOf('\'');
        final int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, quote, SqlCommentStyle.ORACLE);
        assertEquals(expected, DaoSqlLiterals.standardStringStart(sql, quote, closing), sql);
    }

    @Test
    void postgresqlRewritesAContinuedStringAsOneLiteral() {
        final SqlCommentStyle pg = SqlCommentStyle.NESTED_BLOCKS;
        // PostgreSQL reads the second segment with the first segment's rules: plain, so a\c\d.
        assertEquals("x = 'a\\c\\d' AND y = :y", postgres("x = 'a\\'\n'c\\d' AND y = :y", pg, false));
        // A quote continuation cannot carry an E prefix, so the whole string becomes one escape string.
        assertEquals("x = E'ab\\\\' AND y = :y", postgres("x = 'a'\n  'b\\' AND y = :y", pg, false));
        assertEquals("x = E'a\\\\b\\\\'", postgres("x = 'a\\' -- c\n\r\n 'b\\'", pg, false));
        assertEquals("x = N'a\\b'", postgres("x = N'a\\'\n'b'", pg, false));
        assertEquals("x THEN E'a\\\\'", postgres("x THEN'a\\'", pg, false));
        // Without a newline the segments are separate tokens (a syntax error), so only the first is rewritten.
        assertEquals("x = E'a\\\\' 'b'", postgres("x = 'a\\' 'b'", pg, false));
        assertEquals("x = E'a\\\\' /* c */\n'b'", postgres("x = 'a\\' /* c */\n'b'", pg, false));
        assertNull(postgres("x = 'a'\n'b'", pg, false));
        assertNull(postgres("x = 'a\\\\'\n'b'", pg, false));
        // Other prefixes and unterminated continuations are left to the outer scan.
        assertNull(postgres("x = B'1\\'", pg, false));
        assertNull(postgres("x = 'a\\'\n'b", pg, false));
    }

    @Test
    void postgresqlNationalStringsKeepTheirCharacterType() {
        // N'...' is a bpchar value, which ignores trailing spaces in comparisons. An E string alone would be text.
        for (final SqlCommentStyle style : new SqlCommentStyle[] { SqlCommentStyle.NESTED_BLOCKS, SqlCommentStyle.FLAT_BLOCKS }) {
            assertEquals("x = CAST(E'a\\\\' AS CHAR(2)) AND y = :y", postgres("x = N'a\\' AND y = :y", style, false));
            assertEquals("x THEN CAST(E'it''s \\\\' AS CHAR(6))", postgres("x THEN N'it''s \\'", style, false));
            assertEquals("x = CAST(E'a\\\\b\\\\' AS CHAR(4))", postgres("x = n'a\\'\n'b\\'", style, false));
            // The length counts code points, not UTF-16 units.
            assertEquals("x = CAST(E'\ud83d\ude00\\\\' AS CHAR(2))", postgres("x = N'\ud83d\ude00\\'", style, false));
            // When joining removes the backslash before the quote, the prefix stays as written.
            assertEquals("x = N'a\\b'", postgres("x = N'a\\'\n'b'", style, false));
        }
        // CockroachDB documents no national strings, so the database decides.
        assertNull(postgres("x = N'a\\'", SqlCommentStyle.COCKROACHDB, false));
        assertEquals("x = E'a\\\\'", postgres("x = 'a\\'", SqlCommentStyle.COCKROACHDB, false));
    }

    @Test
    void cockroachDbContinuesStringsOnlyAcrossWhitespace() {
        final SqlCommentStyle cockroach = SqlCommentStyle.COCKROACHDB;
        assertEquals("x = 'a\\b'", postgres("x = 'a\\'\n'b'", cockroach, false));
        assertEquals("x = E'a\\\\' -- c\n'b'", postgres("x = 'a\\' -- c\n'b'", cockroach, false));
        assertEquals("x = E'a\\\\'\r'b'", postgres("x = 'a\\'\r'b'", cockroach, false));
        assertEquals("x = 'a\\b'", postgres("x = 'a\\'\r'b'", SqlCommentStyle.NESTED_BLOCKS, false));
    }

    @Test
    void postgresqlColumnsLeaveCommentsToTheOuterScan() {
        // The outer scan rejects the comment in a column expression instead of swallowing it here.
        assertEquals("E'a\\\\' -- c\n'b' AS v", postgres("'a\\' -- c\n'b' AS v", SqlCommentStyle.NESTED_BLOCKS, true));
        assertEquals("'a\\b' AS v", postgres("'a\\'\n'b' AS v", SqlCommentStyle.NESTED_BLOCKS, true));
    }

    @Test
    void postgresqlUnicodeStringsKeepTheirEscapeClause() {
        final SqlCommentStyle pg = SqlCommentStyle.NESTED_BLOCKS;
        assertEquals("x = U&'a!005C' UESCAPE '!' AND y = :y", postgres("x = U&'a\\' UESCAPE '!' AND y = :y", pg, false));
        assertEquals("x = U&'a!005Cb' UESCAPE '!'", postgres("x = U&'a\\'\n'b' /* c */ UESCAPE '!'", pg, false));
        assertEquals("x = U&'a'", postgres("x = U&'a' UESCAPE '\\'", pg, false));
        assertEquals("u&'a!005C' uescape '!' AS v", postgres("U&'a\\' UESCAPE '!' AS v", pg, true));
        assertNull(postgres("x = U&'!\\' UESCAPE '!'", pg, false));
        assertNull(postgres("x = U&'\\0041'", pg, false));
    }

    @Test
    void postgresqlEscapeStringsContinueInEscapeMode() {
        final SqlCommentStyle pg = SqlCommentStyle.NESTED_BLOCKS;
        final String sql = "x = E'a'\n'b\\' ORDER BY id --' AND y = 1";
        final int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, 5, pg);
        assertEquals(7, closing);
        assertNull(DaoSqlLiterals.continuedString(sql, 5, closing, false, pg));
        assertEquals(sql.indexOf("' AND"), DaoSqlLiterals.escapeStringEnd(sql, closing, false, pg));
        assertEquals(closing, DaoSqlLiterals.escapeStringEnd("x = E'a' 'b'", closing, false, pg));
        assertEquals(-1, DaoSqlLiterals.escapeStringEnd("x = E'a'\n'b\\'", closing, false, pg));
    }

    @Test
    void dollarQuotesUseTheEscapeSyntaxOfTheirDialect() {
        assertEquals("x = E'a\\\\b'", quoted("x = $$a\\b$$", SqlCommentStyle.NESTED_BLOCKS));
        assertEquals("x = E'it''s \\\\'", quoted("x = $t$it's \\$t$", SqlCommentStyle.NESTED_BLOCKS));
        assertEquals("x = 'it''s :id'", quoted("x = $$it's :id$$", SqlCommentStyle.NESTED_BLOCKS));
        // H2 reads backslashes literally. Only a backslash before a quote needs an escape string.
        assertEquals("x = 'a\\b'", quoted("x = $$a\\b$$", SqlCommentStyle.H2));
        assertEquals("x = E'a\\\\'''", quoted("x = $$a\\'$$", SqlCommentStyle.H2));
        // Snowflake decodes backslash escapes in ordinary strings and has no E prefix.
        assertEquals("x = 'a\\\\b'", quoted("x = $$a\\b$$", SqlCommentStyle.SNOWFLAKE));
        assertEquals("x = 'C:\\\\'", quoted("x = $$C:\\$$", SqlCommentStyle.SNOWFLAKE));
        assertEquals("x = 'it''s'", quoted("x = $$it's$$", SqlCommentStyle.SNOWFLAKE));
    }

    @Test
    void oracleRewritesKeepTheCharTypeOfATextLiteral() {
        final SqlCommentStyle oracle = SqlCommentStyle.ORACLE;
        assertEquals("x = CAST(REPLACE('C:\\\\', '\\\\', SUBSTR('\\\\', 1, 1)) AS CHAR(3))", quoted("x = 'C:\\'", oracle));
        assertEquals("x = CAST(REPLACE('it''s\\\\', '\\\\', SUBSTR('\\\\', 1, 1)) AS CHAR(5))", quoted("x = 'it''s\\'", oracle));
        assertEquals("x = CAST(REPLACE('a''\\\\', '\\\\', SUBSTR('\\\\', 1, 1)) AS CHAR(3))", quoted("x = q'[a'\\]'", oracle));
        assertEquals("x = CAST(REPLACE(N'\u00e9\\\\', N'\\\\', SUBSTR(N'\\\\', 1, 1)) AS NCHAR(2))", quoted("x = nq'!\u00e9\\!'", oracle));
        // A byte length can differ from the character count, so such a literal keeps the VARCHAR2 result.
        assertEquals("x = REPLACE('\u00e9\\\\', '\\\\', SUBSTR('\\\\', 1, 1))", quoted("x = '\u00e9\\'", oracle));
        assertEquals("x = REPLACE(N'\ud83d\ude00\\\\', N'\\\\', SUBSTR(N'\\\\', 1, 1))", quoted("x = N'\ud83d\ude00\\'", oracle));
        final String longValue = "a".repeat(2000) + "\\";
        assertTrue(quoted("x = '" + longValue + "'", oracle).startsWith("x = REPLACE('"));
        assertTrue(quoted("x = '" + longValue.substring(1) + "'", oracle).endsWith(" AS CHAR(2000))"));
        // Without a backslash the alternative quote only becomes an ordinary string.
        assertEquals("x = 'it''s'", quoted("x = q'[it's]'", oracle));
    }

    @Test
    void literalsNextToAnotherStringAreDetected() {
        for (final String following : new String[] { " 'y'", "/* c */ N'y'", "\n--c\nE'y'", " U&'y'", " nq'[y]'", " q'[y]'", "'y'" }) {
            assertTrue(DaoSqlLiterals.precedesString("$$x$$" + following, 5, SqlCommentStyle.NESTED_BLOCKS, -1), following);
        }
        for (final String following : new String[] { " || 'y'", " ESCAPE'!'", " NOT'y'", " AS y", "" }) {
            assertFalse(DaoSqlLiterals.precedesString("$$x$$" + following, 5, SqlCommentStyle.NESTED_BLOCKS, -1), following);
        }
    }

    @Test
    void unicodeEscapeRejectsDoubledApostrophesAndInvalidCharacters() {
        for (final String sql : new String[] { "x = U&'a\\' UESCAPE '''' AND b = :b", "x = U&'a' UESCAPE '\\'''", "x = U&'a\\' UESCAPE '\\'''",
                "x = U&'a\\' UESCAPE '#''b'", "x = U&'a\\' UESCAPE ' '", "x = U&'a\\' UESCAPE '+'", "x = U&'a\\' UESCAPE '\"'", "x = U&'a\\' UESCAPE 'a'" }) {
            assertNull(chain(sql, SqlCommentStyle.H2), "H2: " + sql);
            assertNull(chain(sql, SqlCommentStyle.HSQLDB), "HSQLDB: " + sql);
            assertNull(postgres(sql, SqlCommentStyle.NESTED_BLOCKS, false), "PG: " + sql);
        }
    }

    @Test
    void unicodeLongSIsNotMisclassifiedAsUescapeOrAs() {
        final String invalidUescape = "x = U&'a\\' UE\u017FCAPE '!'";
        final String invalidDefaultUescape = "x = U&'a\\' UE\u017FCAPE '\\'";
        assertEquals("x = U&'a\\' UE\u017FCAPE '!'", chain(invalidUescape, SqlCommentStyle.HSQLDB));
        assertEquals("x = U&'a\\' UE\u017FCAPE '\\'", chain(invalidDefaultUescape, SqlCommentStyle.HSQLDB));
        assertEquals("x = U&'a\\' UE\u017FCAPE '!'", postgres(invalidUescape, SqlCommentStyle.NESTED_BLOCKS, false));
        assertEquals("x = U&'a\\' UE\u017FCAPE '\\'", postgres(invalidDefaultUescape, SqlCommentStyle.NESTED_BLOCKS, false));

        // HSQLDB bareAlias must not fold a\u017F to AS (leaving the trailing tokens untouched instead of "AS b").
        final String invalidAlias = "'a\\' a\u017F b";
        final StringChain invalidAliasChain = DaoSqlLiterals.stringChain(invalidAlias, 0, true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(invalidAliasChain);
        assertNull(invalidAliasChain.alias());
        assertEquals("u&'a\\\\' a\u017F b", render(invalidAliasChain, invalidAlias, LiteralContext.COLUMN));
        final String validAlias = "'a\\' a\u017F ";
        final StringChain aliasChain = DaoSqlLiterals.stringChain(validAlias, 0, true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(aliasChain);
        assertEquals("u&'a\\\\' AS a\u017F", render(aliasChain, validAlias, LiteralContext.COLUMN));
    }

    @Test
    void sqliteQuotedAliasesAvoidParameterSubscriptsAndGluedBrackets() {
        for (final String sql : new String[] { "SELECT id AS ' :x\\'", "SELECT id AS ' ?\\'", "SELECT id'a:x\\'" }) {
            final int start = sql.indexOf('\'');
            final int closing = sql.lastIndexOf('\'');
            final DaoSqlLiterals.Sqlite sqlite = new DaoSqlLiterals.Sqlite(false);
            final StringBuilder out = new StringBuilder(sql.substring(0, start));
            sqlite.appendTo(out, sql, start, closing, start - 1, start);
            final String rewritten = out.toString();
            assertEquals(0, ParsedSql.parse(rewritten).parameterCount(), rewritten);
        }

        final String glued = "SELECT id'a:x\\'";
        final int start = glued.indexOf('\'');
        final DaoSqlLiterals.Sqlite sqlite = new DaoSqlLiterals.Sqlite(false);
        final StringBuilder out = new StringBuilder(glued.substring(0, start));
        sqlite.appendTo(out, glued, start, glued.lastIndexOf('\''), start - 1, start);
        assertEquals("SELECT id [a:x\\]", out.toString());
    }
}
