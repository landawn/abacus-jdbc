package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.DaoSqlLiterals.LiteralContext;
import com.landawn.abacus.jdbc.DaoSqlLiterals.StringChain;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlDialect;

/**
 * Direct and DAO-proxy tests of the literal rewrites in {@link DaoSqlLiterals} that keep dialect-specific strings
 * intact for the query builder and named parameter parser.
 */
class DaoSqlLiteralsTest extends TestBase {

    @Table(name = "literal_item")
    public static final class Item {
        @Id
        public long id;
        public String name;
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    @DaoConfig(addLimitForSingleQuery = true)
    public interface LimitDao extends ReadOnlyDao<Record, LimitDao> {
    }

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

    private static String hsqldb(final String sql, final boolean column) {
        final SqlCommentStyle style = SqlCommentStyle.HSQLDB;
        final StringChain chain = DaoSqlLiterals.stringChain(sql, sql.indexOf('\''), column, style, style.lastHsqlCarriageReturn(sql));
        return chain == null ? null : render(chain, sql, column ? LiteralContext.COLUMN : LiteralContext.PREDICATE);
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

    private static String rewriteSqliteLastString(final String sql, final int previousStart, final int previousEnd) {
        final int start = sql.indexOf('\'');
        final int closing = sql.lastIndexOf('\'');
        final StringBuilder result = new StringBuilder(sql.substring(0, start));
        new DaoSqlLiterals.Sqlite(false).appendTo(result, sql, start, closing, previousStart, previousEnd);
        return result.append(sql, closing + 1, sql.length()).toString();
    }

    private static String quoted(final String sql, final SqlCommentStyle style) {
        final int start = sql.indexOf('=') + 2;
        final StringBuilder result = new StringBuilder(sql.substring(0, start));
        DaoSqlLiterals.appendQuotedLiteral(result, sql, start, sql.length(), style);
        return result.toString();
    }

    // ---- stringChain (H2 & HSQLDB) ----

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
    void hsqldbCharacterSetIntroducersAreRewrittenWithTheirLiteral() {
        assertEquals("x = REPLACE(_UTF16'a\\\\', '\\\\', CHAR(92))", chain("x = _UTF16 /* c */ 'a\\'", SqlCommentStyle.HSQLDB));
        assertEquals("x = REPLACE(_PUBLIC.UTF8'a\\\\b', '\\\\', CHAR(92))", chain("x = _PUBLIC.UTF8 'a\\' 'b'", SqlCommentStyle.HSQLDB));
        // An introducer must be followed by a plain string.
        assertNull(chain("x = _UTF16 + 1", SqlCommentStyle.HSQLDB));
        // HSQLDB has no E strings, so a lone backslash becomes a Unicode string instead.
        assertEquals("x = u&'a\\\\'", chain("x = 'a\\'", SqlCommentStyle.HSQLDB));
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
    void hsqldbPlainStringBeforeUescapeIsLeftForTheDatabaseToReject() {
        // Previously rewritten to u&'a\\' UESCAPE '!', a valid literal with the value a\\ instead of a syntax error.
        assertNull(hsqldb("x = 'a\\' UESCAPE '!' AND y = :y", false));
        assertNull(hsqldb("x = N'a\\' 'b' UESCAPE '!'", false));
        assertNull(hsqldb("'a\\' uescape '+' v1", true));
        assertNull(hsqldb("x = 'a\\' /* c */ UESCAPE /* d */ '!'", false));
    }

    @Test
    void hsqldbPlainStringsWithoutUescapeClauseAreStillRewritten() {
        assertEquals("x = u&'a\\\\' AND y = :y", hsqldb("x = 'a\\' AND y = :y", false));
        // Without an escape character UESCAPE is an ordinary alias.
        assertEquals("u&'a\\\\' AS UESCAPE", hsqldb("'a\\' UESCAPE", true));
        // A Unicode string keeps its own clause.
        assertEquals("x = U&'a!005C' UESCAPE '!'", hsqldb("x = U&'a\\' UESCAPE '!'", false));
    }

    @ParameterizedTest
    @ValueSource(strings = { "'path\\' ASC", "'path\\' desc", "'path\\' AS", "'path\\' AS   ", "'path\\' + 1", "'path\\' 9", "name || 'path\\' result",
            "U&'path\\' UESCAPE" })
    void aSortDirectionOrExpressionSuffixIsNotABareColumnAlias(final String sql) {
        final StringChain chain = DaoSqlLiterals.stringChain(sql, sql.indexOf('\''), true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(chain);
        assertNull(chain.alias());
        assertEquals(sql.lastIndexOf('\''), chain.end());
    }

    @Test
    void aCompletedEscapeClauseCanBeFollowedByAnAliasNamedUescape() {
        final String sql = "U&'path\\' UESCAPE '!' UESCAPE";
        final StringChain chain = DaoSqlLiterals.stringChain(sql, 2, true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(chain);
        assertEquals("UESCAPE", chain.alias());
        assertEquals(sql.length() - 1, chain.end());
    }

    @Test
    void anExplicitAliasCanBeAKeywordAndMayUseHsqlWhitespace() {
        final String sql = " \t'path\\'\u0085As\u180Edesc";
        final StringChain chain = DaoSqlLiterals.stringChain(sql, sql.indexOf('\''), true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(chain);
        assertEquals("desc", chain.alias());
    }

    @ParameterizedTest
    @ValueSource(strings = { "H2", "HSQLDB" })
    void incompleteFirstSegmentIsLeftToTheScannerButBrokenContinuationsAreRejected(final String dialect) {
        final SqlCommentStyle style = SqlCommentStyle.valueOf(dialect);
        assertNull(DaoSqlLiterals.stringChain("'unfinished", 0, false, style, -1));
        assertThrows(IllegalArgumentException.class, () -> DaoSqlLiterals.stringChain("'path\\' 'unfinished", 0, false, style, -1));
    }

    @Tag("integration")
    @Test
    void hsqldbRejectsUescapeAfterAPlainString() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:hsqldb:mem:uescape_" + UUID.randomUUID(), "SA", "");
             Statement stmt = conn.createStatement()) {
            assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT 'a\\' UESCAPE '!' FROM (VALUES (0))").close());
            try (ResultSet rs = stmt.executeQuery("SELECT U&'a!005C' UESCAPE '!' FROM (VALUES (0))")) {
                rs.next();
                assertEquals("a\\", rs.getString(1));
            }
        }
    }

    // ---- escapeStringEnd & continuedString (PostgreSQL / CockroachDB) ----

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

    // ---- isSqlWhitespace, maySplitH2Strings, afterString ----

    @Test
    void hsqldbAndH2WhitespaceFollowTheirOwnLexers() {
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u0085', SqlCommentStyle.HSQLDB));
        assertFalse(DaoSqlLiterals.isSqlWhitespace('\u001c', SqlCommentStyle.HSQLDB));
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u001c', SqlCommentStyle.H2));
        assertTrue(DaoSqlLiterals.isSqlWhitespace('\u00a0', SqlCommentStyle.H2));
        assertFalse(DaoSqlLiterals.isSqlWhitespace('\u00a0', SqlCommentStyle.NESTED_BLOCKS));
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

    // ---- Sqlite ----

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

    @ParameterizedTest
    @ValueSource(strings = { "?", "?1", ":p", "@p", "$p", "#p", "#{p}" })
    void sqliteQuotedStringAfterABindParameterIsAnAlias(final String parameter) {
        assertEquals("SELECT " + parameter + " [al\\], x", rewriteSqliteLastString("SELECT " + parameter + " 'al\\', x", 7, 7 + parameter.length()));
    }

    @Test
    void sqliteAliasLeavesTheSurroundingNamedParametersVisible() {
        final String sql = rewriteSqliteLastString("SELECT :p 'al\\' FROM t WHERE b = :b", 7, 9);
        assertEquals("SELECT :p [al\\] FROM t WHERE b = :b", sql);
        assertEquals(2, ParsedSql.parse(sql).parameterCount());
    }

    @Test
    void sqliteQuotedStringAfterAnOperatorIsStillAValue() {
        assertEquals("a = REPLACE('v\\\\', '\\\\', CHAR(92))", rewriteSqliteLastString("a = 'v\\'", 2, 3));
    }

    // ---- standardStringStart ----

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

    // ---- precedesString ----

    @Test
    void literalsNextToAnotherStringAreDetected() {
        for (final String following : new String[] { " 'y'", "/* c */ N'y'", "\n--c\nE'y'", " U&'y'", " nq'[y]'", " q'[y]'", "'y'" }) {
            assertTrue(DaoSqlLiterals.precedesString("$$x$$" + following, 5, SqlCommentStyle.NESTED_BLOCKS, -1), following);
        }
        for (final String following : new String[] { " || 'y'", " ESCAPE'!'", " NOT'y'", " AS y", "" }) {
            assertFalse(DaoSqlLiterals.precedesString("$$x$$" + following, 5, SqlCommentStyle.NESTED_BLOCKS, -1), following);
        }
    }

    // ---- appendQuotedLiteral ----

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

    @ParameterizedTest
    @ValueSource(strings = { "q' invalid '", "nq'\tinvalid\t'" })
    void whitespaceCannotDelimitAnOracleAlternativeString(final String sql) {
        final StringBuilder result = new StringBuilder("SELECT ");
        assertThrows(IllegalArgumentException.class, () -> DaoSqlLiterals.appendQuotedLiteral(result, sql, 0, sql.length(), SqlCommentStyle.ORACLE));
        assertEquals("SELECT ", result.toString());
    }

    // ---- Additional literal scanner & rewrite branch coverage ----

    @Test
    void unicodeEscapeValidationAndBoundariesCoverMalformedAndValidCases() {
        // Identifier character immediately before U& prevents it from being treated as a Unicode string prefix.
        assertEquals("xU&E'a\\\\'", render(DaoSqlLiterals.stringChain("xU&'a\\'", 3, false, SqlCommentStyle.H2, -1), "xU&'a\\'", LiteralContext.PREDICATE));
        assertEquals("x = aU&E'a\\\\'", postgres("x = aU&'a\\'", SqlCommentStyle.NESTED_BLOCKS, false));

        // UESCAPE followed by EOF or a non-quote token does not form an escape clause (default '\' escape still applies).
        assertEquals("x = U&'a\\' UESCAPE   ", h2("x = U&'a\\' UESCAPE   "));
        assertEquals("x = U&'a\\' UESCAPE 123", h2("x = U&'a\\' UESCAPE 123"));
        assertEquals("x = U&'a\\' UESCAPE   ", postgres("x = U&'a\\' UESCAPE   ", SqlCommentStyle.NESTED_BLOCKS, false));
        assertEquals("x = U&'a\\' UESCAPE 123", postgres("x = U&'a\\' UESCAPE 123", SqlCommentStyle.NESTED_BLOCKS, false));

        // HSQLDB plain string followed by UESCAPE without a quote is still rewritten (only UESCAPE '...' is rejected).
        assertEquals("x = u&'a\\\\' UESCAPE 1", hsqldb("x = 'a\\' UESCAPE 1", false));

        // Short/unclosed/multi-char/invalid-char UESCAPE literals leave the chain untouched (null).
        for (final String sql : new String[] { "x = U&'a\\' UESCAPE '", "x = U&'a\\' UESCAPE 'ab'", "x = U&'a\\' UESCAPE '''", "x = U&'a\\' UESCAPE '5'",
                "x = U&'a\\' UESCAPE 'F'", "x = U&'a\\' UESCAPE '\uD800'" }) {
            assertNull(h2(sql), "H2: " + sql);
            assertNull(postgres(sql, SqlCommentStyle.NESTED_BLOCKS, false), "PG: " + sql);
        }

        // Valid non-hex letter escape characters above 'F' and 'f' are accepted.
        assertEquals("x = U&'aG005C' UESCAPE 'G'", h2("x = U&'a\\' UESCAPE 'G'"));
        assertEquals("x = U&'ag005C' UESCAPE 'g'", h2("x = U&'a\\' UESCAPE 'g'"));

        // Bare alias starting with '_', and bare alias after U& string without UESCAPE clause.
        final StringChain underscoreAlias = DaoSqlLiterals.stringChain("'path\\' _col", 0, true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(underscoreAlias);
        assertEquals("_col", underscoreAlias.alias());

        final StringChain unicodeAlias = DaoSqlLiterals.stringChain("U&'path\\' myalias", 2, true, SqlCommentStyle.HSQLDB, -1);
        assertNotNull(unicodeAlias);
        assertEquals("myalias", unicodeAlias.alias());

        // Character-set introducer (both unqualified and schema-qualified) terminating at EOF without a following literal.
        assertNull(chain("x = _UTF16", SqlCommentStyle.HSQLDB));
        assertNull(chain("x = _PUBLIC.UTF8", SqlCommentStyle.HSQLDB));

        // HSQLDB whitespace rejects control characters below '\t'.
        assertFalse(DaoSqlLiterals.isSqlWhitespace('\u0008', SqlCommentStyle.HSQLDB));
    }

    @Test
    void postgresqlAndCockroachDbContinuationHandlesFormFeedVerticalTabMinusCommentsAndEof() {
        final SqlCommentStyle pg = SqlCommentStyle.NESTED_BLOCKS;
        final SqlCommentStyle cockroach = SqlCommentStyle.COCKROACHDB;

        // Form feed and vertical tab in PostgreSQL vs vertical tab rejection in CockroachDB.
        assertEquals("x = 'a\\b'", postgres("x = 'a\\'\n\f'b'", pg, false));
        assertEquals("x = 'a\\b'", postgres("x = 'a\\'\n\u000B'b'", pg, false));
        assertEquals("x = E'a\\\\'\n\u000B'b'", postgres("x = 'a\\'\n\u000B'b'", cockroach, false));

        // Single '-' (not '--'), line comment reaching EOF, line comment terminated by '\r', trailing newline at EOF, and newline before non-quote.
        assertEquals("x = E'a\\\\' - 1", postgres("x = 'a\\' - 1", pg, false));
        assertEquals("x = E'a\\\\' -- eof", postgres("x = 'a\\' -- eof", pg, false));
        assertEquals("x = 'a\\b'", postgres("x = 'a\\' -- c\r'b'", pg, false));
        assertEquals("x = E'a\\\\'\n", postgres("x = 'a\\'\n", pg, false));
        assertEquals("x = E'a\\\\'\nAND y = 1", postgres("x = 'a\\'\nAND y = 1", pg, false));
    }

    @Test
    void sqliteFromListTrackingTrailingPatternsAndPrecedesStringVariants() {
        // Comma before FROM (from == null), comma in FROM (from.get(0) == true), comma after WHERE (from.get(0) == false), and JOIN.
        final DaoSqlLiterals.Sqlite sqlite = new DaoSqlLiterals.Sqlite(false);
        sqlite.token(',', null, 0);
        final StringBuilder beforeFrom = new StringBuilder("SELECT a, ");
        sqlite.appendTo(beforeFrom, "SELECT a, 'v\\'", 10, 13, 8, 9);
        assertEquals("SELECT a, REPLACE('v\\\\', '\\\\', CHAR(92))", beforeFrom.toString());

        sqlite.token('F', "FROM", 0);
        sqlite.token(',', null, 0);
        final StringBuilder inFrom = new StringBuilder("FROM t1, ");
        sqlite.appendTo(inFrom, "FROM t1, 't2\\'", 9, 13, 7, 8);
        assertEquals("FROM t1, [t2\\]", inFrom.toString());

        sqlite.token('W', "WHERE", 0);
        sqlite.token(',', null, 0);
        final StringBuilder afterWhere = new StringBuilder("WHERE a = ");
        sqlite.appendTo(afterWhere, "WHERE a = 'v\\'", 10, 13, 8, 9);
        assertEquals("WHERE a = REPLACE('v\\\\', '\\\\', CHAR(92))", afterWhere.toString());

        sqlite.token('J', "JOIN", 0);
        final StringBuilder afterJoin = new StringBuilder("JOIN ");
        sqlite.appendTo(afterJoin, "JOIN 't3\\'", 5, 9, 0, 4);
        assertEquals("JOIN [t3\\]", afterJoin.toString());

        // sqliteTrailingPattern: doubled apostrophe followed by whitespace, by marker chars (":?#/-;"), or by safe text.
        final DaoSqlLiterals.Sqlite patternSqlite = new DaoSqlLiterals.Sqlite(false);
        final String safePattern = "a LIKE 'x''y\\'";
        assertFalse(patternSqlite.needsRewrite(safePattern, safePattern.indexOf('\''), safePattern.lastIndexOf('\''), "LIKE"));

        final String spacePattern = "a LIKE 'x'' y\\'";
        assertTrue(patternSqlite.needsRewrite(spacePattern, spacePattern.indexOf('\''), spacePattern.lastIndexOf('\''), "LIKE"));

        final String colonPattern = "a LIKE 'x'':p\\'";
        assertTrue(patternSqlite.needsRewrite(colonPattern, colonPattern.indexOf('\''), colonPattern.lastIndexOf('\''), "LIKE"));

        // precedesString: uppercase NQ, mixed nQ/Nq, and lowercase n'.
        for (final String following : new String[] { " NQ'[y]'", " nQ'[y]'", " Nq'[y]'", " n'y'" }) {
            assertTrue(DaoSqlLiterals.precedesString("$$x$$" + following, 5, SqlCommentStyle.NESTED_BLOCKS, -1), following);
        }
    }

    // ---- DAO proxy dialect rewrites ----

    /**
     * Literal rewrites through the DAO proxy. Statements rendered for PostgreSQL run on H2, which joins adjacent strings
     * and reads E and U&amp; strings, so the tests also check the decoded value.
     */
    @Nested
    class DaoProxyDialectTests extends DaoImplAnnotatedQueryTestSupport {

        private static JdbcDataSource h2DataSource() {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:literal_" + UUID.randomUUID());
            return source;
        }

        private static Statement schema(final Connection conn) throws SQLException {
            final Statement stmt = conn.createStatement();
            stmt.execute("CREATE TABLE literal_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            stmt.executeUpdate("INSERT INTO literal_item VALUES (1, 'a\\'), (2, 'xy'), (3, 'x''y')");
            return stmt;
        }

        private static ItemDao dao(final DataSource source, final String product) {
            return product == null ? JdbcUtil.createDao(ItemDao.class, source)
                    : JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build());
        }

        private static String project(final ItemDao dao, final String expression) throws SQLException {
            final Collection<String> projection = List.of(expression + " AS txt", "id");
            try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                return query.list(row -> row.getString(1) + ":" + row.getLong(2)).toString();
            }
        }

        private static List<Long> ids(final ItemDao dao, final String predicate) throws SQLException {
            // The named binding follows the literal, so a literal that hides it fails to bind.
            try (var query = dao.prepareNamedQuery(Filters.and(Filters.expr(predicate), Filters.gt("id", 0L)))) {
                return query.list(row -> row.getLong("id"));
            }
        }

        @Test
        void postgresqlContinuedStringsKeepTheirValueAndLaterBindings() throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, "PostgreSQL");
                // PostgreSQL reads the continuation with the escape rules of the first segment. An E prefix on the first segment
                // alone used to make it read c\d as cd. A rewritten second segment ended the continuation with a syntax error.
                for (final String[] chain : new String[][] { { "'a\\'\n'c\\d'", "a\\c\\d" }, { "'a'\n'b\\'", "ab\\" }, { "'a\\'\n\t 'b\\'\n'c'", "a\\b\\c" },
                        { "N'a\\'\n'b'", "a\\b" }, { "'it''s\\'\n'x'", "it's\\x" } }) {
                    assertEquals("[" + chain[1] + ":2]", project(dao, chain[0]), chain[0]);
                    assertEquals(List.of(1L, 2L, 3L), ids(dao, chain[0] + " = '" + chain[1].replace("'", "''") + "'"), chain[0]);
                }
                // A national string that needs an escape string becomes a CHAR cast instead of text.
                assertEquals(List.of(1L), ids(dao, "name = N'a\\'"));
                assertEquals("[ab\\:2]", project(dao, "CASE WHEN id = 2 THEN N'ab\\' END"));
                assertEquals(List.of(1L), ids(dao, "name = 'a'\n'\\'"));
                assertEquals(List.of(1L), ids(dao, "name = 'a\\'\n''"));
                assertEquals(List.of(2L), ids(dao, "name = 'x'\n'y' AND 'p\\' = 'p\\'"));
                assertEquals(1, stmt.executeUpdate("UPDATE literal_item SET name = 'a\\c\\d' WHERE id = 1"));
                assertEquals(List.of(1L), ids(dao, "name = 'a\\'\n'c\\d'"));
            }
        }

        @Test
        void postgresqlEscapeStringContinuationsHideNoClauses() throws SQLException {
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source,
                    SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL", "16")).build());
            // The continuation is an E string as well, so its \' does not end it. ORDER BY and the comment marker are text.
            final String predicate = "name = E'a'\n'b\\' ORDER BY id --'";
            assertEquals(0, dao.count(Filters.expr(predicate)));
            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection).prepareStatement(sql.capture());
            assertTrue(sql.getValue().contains("WHERE " + predicate), sql.getValue());
        }

        @ParameterizedTest
        @ValueSource(strings = { "PostgreSQL", "H2" })
        void unicodeStringsWithACustomEscapeKeepLaterBindings(final String product) throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, product);
                assertEquals(List.of(1L), ids(dao, "name = U&'a\\' UESCAPE '!'"));
                assertEquals(List.of(1L), ids(dao, "name = U&'!0061\\' UESCAPE '!'"));
                assertEquals("[xya\\:2]", project(dao, "name || U&'a\\' UESCAPE '!'"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "-", "H2" })
        void h2UnicodeEscapeBeforeABackslashStaysInvalid(final String product) throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, product.equals("-") ? null : product);
                for (final String literal : List.of("U&'!\\' UESCAPE '!'", "U&'!' '\\' UESCAPE '!'")) {
                    assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT " + literal));
                    // Encoding the backslash as !005C used to complete the dangling escape, so the statement matched !005C.
                    stmt.executeUpdate("UPDATE literal_item SET name = '!005C' WHERE id = 2");
                    assertThrows(Exception.class, () -> dao.count(Filters.expr("name = " + literal)), literal);
                    assertThrows(Exception.class, () -> ids(dao, "name = " + literal), literal);
                }
                // A doubled escape character is complete, so the backslash can be encoded.
                assertEquals(List.of(1L), ids(dao, "name = U&'a!!\\' UESCAPE '!' OR name = U&'a\\' UESCAPE '!'"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "-", "H2" })
        void alternativeQuotesNextToAStringAreLeftForTheDatabaseToReject(final String product) throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, product.equals("-") ? null : product);
                for (final String predicate : List.of("name = 'x' $$y$$", "name = 'x'$$y$$", "name = $$x$$ $$y$$", "name = $$x$$'y'",
                        "name = $$x$$ /* c */ 'y'")) {
                    assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT * FROM literal_item WHERE " + predicate), predicate);
                    // As ordinary strings, H2 joined them into xy (or x'y), so the filter, an UPDATE or a DELETE matched rows.
                    assertThrows(Exception.class, () -> dao.count(Filters.expr(predicate)), predicate);
                    assertThrows(Exception.class, () -> dao.list(Filters.expr(predicate)), predicate);
                    assertThrows(Exception.class, () -> dao.delete(Filters.expr(predicate)), predicate);
                }
                assertEquals(3, dao.count(Filters.gt("id", 0L)));
                // Separated by an operator, the literals are still rewritten and still match.
                assertEquals(1, dao.count(Filters.expr("name = $$x$$ || 'y'")));
                assertEquals(1, dao.count(Filters.expr("name = 'x' || $$'y$$")));
            }
        }

        @Test
        void postgresqlDollarQuoteAfterAStringOnTheNextLineStaysSeparate() throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, "PostgreSQL");
                // PostgreSQL rejects a dollar quote as a continuation. Rewritten to 'y', it would have continued 'x'.
                assertThrows(Exception.class, () -> dao.count(Filters.expr("name = 'x'\n$$y$$")));
                assertEquals(1, dao.count(Filters.expr("name = 'x' || $$y$$")));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "PostgreSQL", "H2" })
        void patternOperatorsTouchingTheQuoteKeepLaterBindings(final String product) throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao dao = dao(ds, product);
                // ILIKE was not a known keyword, so the literal was not rewritten and the named parser hid the binding.
                // The backslash is the default LIKE escape character. Choose another one so the pattern matches a\.
                assertEquals(List.of(1L), ids(dao, "name ILIKE'A\\' ESCAPE '!'"));
                assertEquals(List.of(1L), ids(dao, "name NOT ILIKE'x%' AND name ILIKE'a\\' ESCAPE '!'"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "Snowflake", "H2" })
        void slashLineCommentsCannotSwallowTheRestOfAConfiguredPredicate(final String product) throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                // H2 also reads // as a line comment, so it can run the SQL rendered for Snowflake.
                final ItemDao dao = dao(ds, product);
                final String predicate = "id > 0 // note\n AND id = 2";
                // The builder joined the lines, so Snowflake read AND id = 2 as part of the comment and matched every row.
                assertEquals(1, dao.count(Filters.expr(predicate)));
                assertEquals(List.of(2L), dao.list(Filters.expr(predicate)).stream().map(item -> item.id).toList());
                assertEquals(2L, dao.findFirst(Filters.expr(predicate)).get().id);
                assertEquals(List.of(2L), ids(dao, predicate));
                assertEquals(1, dao.count(Filters.expr("name = 'a//b' OR " + predicate)));
            }
        }

        @Test
        void detectedSnowflakeSlashCommentsAreRemovedBeforeBuilding() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Snowflake");
            final LimitDao dao = create(LimitDao.class);
            assertEquals(0, dao.count(Filters.expr("id > 0 // note\n AND id = 2")));
            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection).prepareStatement(sql.capture());
            assertFalse(sql.getValue().contains("note"), sql.getValue());
            assertTrue(sql.getValue().replaceAll("\\s+", " ").endsWith("WHERE id > 0 AND id = 2"), sql.getValue());
        }

        @Test
        void detectedDialectIsReusedForLaterLiterals() throws SQLException {
            final JdbcDataSource ds = h2DataSource();
            try (Connection conn = ds.getConnection();
                 Statement stmt = schema(conn)) {
                final ItemDao detected = dao(ds, null);
                final ItemDao configured = JdbcUtil.createDao(ItemDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build());
                for (final ItemDao dao : List.of(detected, configured)) {
                    // The first literal resolves the dialect. Later calls scan with it directly, with the same results.
                    for (int i = 0; i < 2; i++) {
                        assertEquals(1, dao.count(Filters.expr("name = 'a\\' ORDER BY id")));
                        assertEquals(2, dao.count(Filters.expr("id > 1 -- note\n ORDER BY id DESC")));
                        assertEquals(3L, dao.findFirst(Filters.expr("id > 1 -- note\n ORDER BY id DESC")).get().id);
                        assertFalse(dao.exists(Filters.expr("name = 'a\\' || $$b$$")));
                    }
                }
            }
        }
    }
}
