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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.Strings;

/** Renders mapped DAO and join columns with the caller's requested labels, in encounter order. */
final class MappedSelect {
    private static final String SELECT_PREFIX = "SELECT ";

    private MappedSelect() {
    }

    static SqlBuilder column(final Dsl dsl, final BeanInfo bean, final String name) {
        return column(dsl, name, canonicalName(bean, name));
    }

    private static SqlBuilder column(final Dsl dsl, final String name, final String canonical) {
        return canonical == null || canonical.equals(name) ? dsl.select(name) : dsl.select(Map.of(canonical, name));
    }

    /**
     * Applies the table mapping before the query predicates. The normal property and expression path
     * needs no copy. Use explicit aliases only when the SQL builder needs a different property spelling.
     */
    static SP build(final Dsl dsl, final BeanInfo bean, final Collection<String> names, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        String[] requestedNames = null;
        String[] canonicalNames = null;
        boolean hasUnmappedBeforeMismatch = false;
        int index = 0;

        for (final String name : names) {
            final String canonical = canonicalName(bean, name);

            if (canonicalNames != null) {
                requestedNames[index] = name;
                canonicalNames[index] = canonical;
            } else if (canonical != null && !canonical.equals(name)) {
                // WHY: Resolve DaoUtil.selectedProperty once per element. For earlier elements before the first
                // mismatch, either every one had canonical.equals(name) (when !hasUnmappedBeforeMismatch), or at
                // least one was unmapped so withAliases() will be bypassed and mixed() only needs name vs canonical.
                final int size = names.size();
                requestedNames = new String[size];
                canonicalNames = new String[size];
                int prev = 0;
                for (final String earlier : names) {
                    if (prev == index) {
                        break;
                    }
                    requestedNames[prev] = earlier;
                    canonicalNames[prev] = earlier;
                    prev++;
                }
                requestedNames[index] = name;
                canonicalNames[index] = canonical;
            } else if (canonical == null) {
                hasUnmappedBeforeMismatch = true;
            }

            index++;
        }

        if (canonicalNames == null) {
            return finish.apply(from.apply(dsl.select(names)));
        }

        return hasUnmappedBeforeMismatch ? mixed(dsl, requestedNames, canonicalNames, from, finish)
                : withAliases(dsl, requestedNames, canonicalNames, from, finish);
    }

    private static String canonicalName(final BeanInfo bean, final String name) {
        final PropInfo property = DaoUtil.selectedProperty(bean, name);
        return property == null ? null : property.name;
    }

    private static SP withAliases(final Dsl dsl, final String[] requestedNames, final String[] canonicalNames, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        // Only canonical names are reliably mapped and qualified. OWNERCODE can otherwise become ownercode,
        // or owner_code can be ambiguous when the junction table exposes a column of the same name.
        final Map<String, String> aliases = LinkedHashMap.newLinkedHashMap(requestedNames.length);
        for (int i = 0; i < requestedNames.length; i++) {
            final String canonical = canonicalNames[i];
            if (canonical == null || aliases.put(canonical, requestedNames[i]) != null) {
                return mixed(dsl, requestedNames, canonicalNames, from, finish);
            }
        }

        return finish.apply(from.apply(dsl.select(aliases)));
    }

    // A map cannot express a raw SQL expression or two labels for one column. Keep the DSL in charge
    // of rendering each item, including quoting and qualification. Bind the predicate only once.
    private static SP mixed(final Dsl dsl, final String[] requestedNames, final String[] canonicalNames, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        if (requestedNames.length == 1) {
            return finish.apply(from.apply(column(dsl, requestedNames[0], canonicalNames[0])));
        }

        // The projection and a quoted table name can both contain " FROM ". Measure the common
        // table clause with a literal projection instead of searching the caller's SQL for it.
        final String template = from.apply(dsl.select("1")).build().query();
        if (!template.startsWith(SELECT_PREFIX)) {
            throw new IllegalStateException("Unexpected SELECT template: " + template);
        }
        final int fromIndex = template.indexOf(" FROM ");
        if (fromIndex < 0) {
            throw new IllegalStateException("Cannot locate the FROM clause in: " + template);
        }
        final String fromClause = template.substring(fromIndex);
        final int fromLength = fromClause.length();

        // Render the remaining columns (1..n-1) once each, then render column 0 once with finish()
        // and splice ", col1, ..., colN" right before the outer FROM clause so leading modifiers such as
        // DISTINCT/TOP remain before column 0. Only conflicting MySQL scans need an extra render.
        final StringBuilder suffix = new StringBuilder();
        for (int i = 1; i < requestedNames.length; i++) {
            final String part = from.apply(column(dsl, requestedNames[i], canonicalNames[i])).build().query();
            if (!part.startsWith(SELECT_PREFIX) || part.length() < SELECT_PREFIX.length() + fromLength || !part.endsWith(fromClause)) {
                throw new IllegalStateException("Unexpected SELECT clause generated for column '" + requestedNames[i] + "': " + part);
            }
            suffix.append(", ").append(part, SELECT_PREFIX.length(), part.length() - fromLength);
        }

        final SP result = finish.apply(from.apply(column(dsl, requestedNames[0], canonicalNames[0])));
        final String sql = result.query();
        final SqlDialect.ProductInfo productInfo = dsl.sqlDialect() == null ? null : dsl.sqlDialect().productInfo();
        final SqlScanDialect scanDialect = SqlScanDialect.of(productInfo);
        int offset = findOuterFromOffset(sql, fromClause, scanDialect);
        // ProductInfo has no session sql_mode. Retry the whole scan (including any CTE) for
        // NO_BACKSLASH_ESCAPES. If both scans find a FROM, prefer the one following the actual
        // first expression over a match inside a literal in the projection or a later predicate.
        if (scanDialect.escapes() == StringEscapes.MYSQL && sql.indexOf('\\') >= 0) {
            final int alternative = findOuterFromOffset(sql, fromClause, scanDialect.withoutBackslashEscapes());
            if (offset < 0) {
                offset = alternative;
            } else if (alternative >= 0 && alternative != offset) {
                // Only ambiguous scans need another render. A mapped property can be qualified,
                // renamed and aliased, so its Java name cannot identify the true projection end.
                final String first = from.apply(column(dsl, requestedNames[0], canonicalNames[0])).build().query();
                final int length = first.length() - SELECT_PREFIX.length() - fromLength;
                final boolean escaped = followsProjection(sql, offset, first, length);
                final boolean standard = followsProjection(sql, alternative, first, length);
                if (standard && !escaped) {
                    offset = alternative;
                } else if (standard == escaped) {
                    // A CTE literal can even repeat the entire SELECT. The wrong mode then sees the end
                    // of the literal as an opening quote. Never splice into a still-ambiguous statement.
                    final boolean escapedTail = balancedMySqlTail(sql, offset, scanDialect.escapes());
                    final boolean standardTail = balancedMySqlTail(sql, alternative, StringEscapes.STANDARD);
                    if (escapedTail == standardTail) {
                        throw new IllegalStateException("Ambiguous MySQL SELECT projection in: " + sql);
                    }
                    if (standardTail) {
                        offset = alternative;
                    }
                }
            }
        }
        if (offset < 0) {
            throw new IllegalStateException("Cannot locate the SELECT projection in: " + sql);
        }

        return new SP(sql.substring(0, offset) + suffix + sql.substring(offset), result.parameters());
    }

    private static boolean followsProjection(final String sql, final int offset, final String first, final int length) {
        final int start = offset - length;
        // The builder separates the first column from SELECT or its modifiers. A suffix of another
        // expression (for example "id" in "valid" or "t.id") cannot identify that column.
        return length > 0 && start > 0 && Character.isWhitespace(sql.charAt(start - 1)) && sql.regionMatches(start, first, SELECT_PREFIX.length(), length);
    }

    private static boolean balancedMySqlTail(final String sql, final int start, final StringEscapes escapes) {
        final int len = sql.length();
        int depth = 0;
        for (int i = start; i < len;) {
            final char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = skipQuotedToken(sql, i, len, escapes);
                if (i > len) {
                    return false;
                }
            } else {
                final int after = skipComment(sql, i, len, SqlCommentStyle.MYSQL);
                if (after > i) {
                    i = after;
                    continue;
                }
                if (ch == '(') {
                    depth++;
                } else if (ch == ')' && --depth < 0) {
                    return false;
                }
                i++;
            }
        }
        return depth == 0;
    }

    private enum DollarQuoteMode {
        NONE, UNTAGGED_ONLY, FULL;

        static DollarQuoteMode of(final SqlDialect.ProductInfo productInfo) {
            // Keep $price$ and $$ available as identifiers on dialects without dollar quoting.
            if (productInfo == null || productInfo.isPostgreSQL() || Strings.containsAnyIgnoreCase(productInfo.name(), "DuckDB", "CockroachDB")) {
                return FULL;
            }
            return productInfo.isH2() || Strings.containsIgnoreCase(productInfo.name(), "Snowflake") ? UNTAGGED_ONLY : NONE;
        }
    }

    private enum StringEscapes {
        STANDARD, E_PREFIX, SNOWFLAKE, MYSQL
    }

    private enum Brackets {
        AUTO, IDENTIFIERS, ARRAYS
    }

    private record SqlScanDialect(SqlCommentStyle commentStyle, Brackets brackets, DollarQuoteMode dollarQuoteMode, boolean oracleQQuotes,
            StringEscapes escapes) {
        static SqlScanDialect of(final SqlDialect.ProductInfo productInfo) {
            final SqlCommentStyle commentStyle = SqlCommentStyle.of(productInfo);
            final Brackets brackets = productInfo == null ? Brackets.AUTO
                    : productInfo.isSQLite() || productInfo.isSQLServer() || SqlIdentifierUtil.usesBracketQuotes(productInfo.name()) ? Brackets.IDENTIFIERS
                            : Brackets.ARRAYS;
            final DollarQuoteMode dollarQuoteMode = DollarQuoteMode.of(productInfo);
            // WHY: Oracle supports alternative quote literals q'<d>...<close-d>' and nq'<d>...<close-d>' whose inner
            // single quotes and FROM/SELECT keywords must be skipped as one string literal rather than closing early.
            final boolean oracleQQuotes = productInfo != null && productInfo.isOracle();
            final StringEscapes escapes;
            if (commentStyle == SqlCommentStyle.MYSQL) {
                escapes = StringEscapes.MYSQL;
            } else if (productInfo != null && Strings.containsIgnoreCase(productInfo.name(), "Snowflake")) {
                escapes = StringEscapes.SNOWFLAKE;
            } else if (dollarQuoteMode == DollarQuoteMode.FULL || commentStyle == SqlCommentStyle.H2) {
                escapes = StringEscapes.E_PREFIX;
            } else {
                escapes = StringEscapes.STANDARD;
            }
            return new SqlScanDialect(commentStyle, brackets, dollarQuoteMode, oracleQQuotes, escapes);
        }

        SqlScanDialect withoutBackslashEscapes() {
            return new SqlScanDialect(commentStyle, brackets, dollarQuoteMode, oracleQQuotes, StringEscapes.STANDARD);
        }
    }

    private static int findOuterSelectEnd(final String sql, final SqlScanDialect dialect) {
        final int len = sql.length();
        final int i = skipWhitespaceAndComments(sql, 0, len, dialect.commentStyle());

        if (matchesKeyword(sql, i, "SELECT")) {
            return i + "SELECT".length();
        }

        if (!matchesKeyword(sql, i, "WITH")) {
            return -1;
        }

        final int afterWith = i + "WITH".length();
        return scanOuter(sql, afterWith, i, afterWith, null, dialect);
    }

    private static int findOuterFromOffset(final String sql, final String fromClause, final SqlScanDialect dialect) {
        final int selectEnd = findOuterSelectEnd(sql, dialect);
        return selectEnd < 0 ? -1 : scanOuter(sql, selectEnd, -1, -1, fromClause, dialect);
    }

    /**
     * Scans {@code sql} from {@code start} tracking parenthesis and SQL array depths while skipping comments, quoted
     * literals/identifiers, dialect-gated dollar-quoted strings, and Oracle alternative quote literals.
     *
     * <p>When {@code fromClause} is {@code null}, returns the end offset of the first top-level {@code SELECT} keyword
     * (used to step past a leading {@code WITH} CTE). When {@code fromClause} is non-{@code null}, returns the start
     * offset of the first top-level occurrence of {@code fromClause} honoring trailing word boundaries.</p>
     */
    private static int scanOuter(final String sql, final int start, final int initialPrevStart, final int initialPrevEnd, final String fromClause,
            final SqlScanDialect dialect) {
        final int len = sql.length();
        final int fromLength = fromClause == null ? 0 : fromClause.length();
        final boolean endsWithWord = fromClause != null && isWordChar(fromClause.charAt(fromLength - 1));
        final SqlCommentStyle commentStyle = dialect.commentStyle();
        final Brackets brackets = dialect.brackets();
        final DollarQuoteMode dollarQuoteMode = dialect.dollarQuoteMode();
        final boolean oracleQQuotes = dialect.oracleQQuotes();

        int i = start;
        int depth = 0;
        int arrayDepth = 0;
        int previousTokenStart = initialPrevStart;
        int previousTokenEnd = initialPrevEnd;

        while (i < len) {
            if (fromClause != null && depth == 0 && arrayDepth == 0 && sql.startsWith(fromClause, i)) {
                final int after = i + fromLength;
                if (!endsWithWord || after == len || !isWordChar(sql.charAt(after))) {
                    return i;
                }
            }

            final char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }

            final int afterComment = skipComment(sql, i, len, commentStyle);
            if (afterComment > i) {
                i = afterComment;
                continue;
            }

            if (ch == '(') {
                depth++;
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == '[' && (brackets == Brackets.ARRAYS || arrayDepth > 0 || (brackets == Brackets.AUTO
                    && JdbcCodeGenerationUtil.startsArrayExpression(sql, i, previousTokenStart, previousTokenEnd, commentStyle, false)))) {
                // Only an unspecified dialect needs the heuristic. A standalone array can start
                // the projection and its literals must follow the same escape rules as the outer SQL.
                arrayDepth++;
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == ']' && arrayDepth > 0) {
                arrayDepth--;
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                final int end = skipQuotedToken(sql, i, len, dialect.escapes());
                previousTokenStart = i;
                previousTokenEnd = end;
                i = end;
            } else if (oracleQQuotes && (ch == 'q' || ch == 'Q' || ch == 'n' || ch == 'N') && (i == 0 || !isWordChar(sql.charAt(i - 1)))) {
                final int end = skipOracleQQuotedString(sql, i, len);
                if (end > i) {
                    previousTokenStart = i;
                    previousTokenEnd = end;
                    i = end;
                } else {
                    final int tokenStart = i;
                    i++;
                    while (i < len && isWordChar(sql.charAt(i))) {
                        i++;
                    }
                    previousTokenStart = tokenStart;
                    previousTokenEnd = i;
                }
            } else if (ch == '$' && dollarQuoteMode != DollarQuoteMode.NONE && (i == 0 || !isWordChar(sql.charAt(i - 1)))) {
                final int end = skipDollarQuotedString(sql, i, len, dollarQuoteMode);
                if (end > i) {
                    previousTokenStart = i;
                    previousTokenEnd = end;
                    i = end;
                } else {
                    final int tokenStart = i;
                    i++;
                    while (i < len && isWordChar(sql.charAt(i))) {
                        i++;
                    }
                    previousTokenStart = tokenStart;
                    previousTokenEnd = i;
                }
            } else if (isWordChar(ch)) {
                final int tokenStart = i;
                i++;
                while (i < len && isWordChar(sql.charAt(i))) {
                    i++;
                }
                if (fromClause == null && depth == 0 && arrayDepth == 0 && (i - tokenStart) == "SELECT".length()
                        && sql.regionMatches(true, tokenStart, "SELECT", 0, "SELECT".length())) {
                    return i;
                }
                previousTokenStart = tokenStart;
                previousTokenEnd = i;
            } else {
                previousTokenStart = i;
                previousTokenEnd = ++i;
            }
        }

        return -1;
    }

    private static int skipWhitespaceAndComments(final String sql, int i, final int len, final SqlCommentStyle commentStyle) {
        while (i < len) {
            if (Character.isWhitespace(sql.charAt(i))) {
                i++;
                continue;
            }
            final int skipped = skipComment(sql, i, len, commentStyle);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            break;
        }
        return i;
    }

    private static int skipQuotedToken(final String sql, final int i, final int len, final StringEscapes escapes) {
        final char ch = sql.charAt(i);
        final char closing = ch == '[' ? ']' : ch;
        // SQLite can use e'path\' as a column followed by an alias. Only interpret E as a prefix on
        // dialects with escape strings. Snowflake escapes single-quoted strings but doubles identifier quotes.
        final boolean backslashEscapes = switch (escapes) {
            case STANDARD -> false;
            case MYSQL -> ch == '\'' || ch == '"';
            case SNOWFLAKE -> ch == '\'';
            case E_PREFIX -> ch == '\'' && i > 0 && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E') && (i == 1 || !isWordChar(sql.charAt(i - 2)));
        };
        int j = i + 1;
        while (j < len) {
            final char c = sql.charAt(j);
            if (backslashEscapes && c == '\\') {
                j += 2;
                continue;
            }
            if (c == closing) {
                if (j + 1 < len && sql.charAt(j + 1) == closing) {
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j++;
        }
        // Distinguish a missing delimiter from one at the very end when resolving conflicting MySQL scans.
        return len + 1;
    }

    /**
     * Skips an Oracle alternative quote literal ({@code q'<d>...<close-d>'} or {@code nq'<d>...<close-d>'},
     * case-insensitive) starting at {@code i}. Paired delimiters ({@code []}, {@code ()}, {@code {}}, {@code <>}) close
     * with their matching partner; any other single character closes with itself. Unclosed literals advance to
     * {@code len}.
     */
    private static int skipOracleQQuotedString(final String sql, final int i, final int len) {
        final char ch = sql.charAt(i);
        final int quoteIndex;
        if ((ch == 'q' || ch == 'Q') && i + 1 < len && sql.charAt(i + 1) == '\'') {
            quoteIndex = i + 1;
        } else if ((ch == 'n' || ch == 'N') && i + 2 < len && (sql.charAt(i + 1) == 'q' || sql.charAt(i + 1) == 'Q') && sql.charAt(i + 2) == '\'') {
            quoteIndex = i + 2;
        } else {
            return i;
        }

        final int delimIndex = quoteIndex + 1;
        if (delimIndex >= len) {
            return len;
        }

        final char openDelim = sql.charAt(delimIndex);
        final char closeDelim = switch (openDelim) {
            case '[' -> ']';
            case '(' -> ')';
            case '{' -> '}';
            case '<' -> '>';
            default -> openDelim;
        };

        for (int j = delimIndex + 1; j + 1 < len; j++) {
            if (sql.charAt(j) == closeDelim && sql.charAt(j + 1) == '\'') {
                return j + 2;
            }
        }
        return len;
    }

    /**
     * Skips a dialect-supported dollar-quoted string literal ({@code $$...$$} or {@code $tag$...$tag$}) starting at
     * {@code i}. Positional parameter markers such as {@code $1} and tagged delimiters when {@code mode} is
     * {@link DollarQuoteMode#UNTAGGED_ONLY} are left untouched. The caller skips this check entirely for
     * {@link DollarQuoteMode#NONE}.
     */
    private static int skipDollarQuotedString(final String sql, final int i, final int len, final DollarQuoteMode mode) {
        int j = i + 1;
        if (j >= len) {
            return i;
        }

        final char first = sql.charAt(j);
        if (first != '$') {
            if (mode == DollarQuoteMode.UNTAGGED_ONLY || !isDollarTagStart(first)) {
                return i;
            }
            j++;
            while (j < len && isDollarTagPart(sql.charAt(j))) {
                j++;
            }
            if (j >= len || sql.charAt(j) != '$') {
                return i;
            }
        }

        final int delimEnd = j + 1;
        final String delimiter = sql.substring(i, delimEnd);
        final int close = sql.indexOf(delimiter, delimEnd);
        return close >= 0 ? close + delimiter.length() : len;
    }

    private static boolean isDollarTagStart(final char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_' || ch >= 0x80;
    }

    private static boolean isDollarTagPart(final char ch) {
        return isDollarTagStart(ch) || (ch >= '0' && ch <= '9');
    }

    private static int skipComment(final String sql, final int i, final int len, final SqlCommentStyle commentStyle) {
        final char ch = sql.charAt(i);
        // WHY: Honor dialect-specific comment rules (MySQL '#' excluding '#{' placeholders and whitespace-delimited
        // '--', H2 '//', and nested vs. flat '/* ... */' block comments) so comment text never masks or fabricates
        // outer SELECT/FROM boundaries.
        if (ch == '#' && commentStyle == SqlCommentStyle.MYSQL && !(i + 1 < len && sql.charAt(i + 1) == '{')) {
            int j = i + 1;
            while (j < len && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') {
                j++;
            }
            return j;
        }

        if (i + 1 >= len) {
            return i;
        }

        final char next = sql.charAt(i + 1);
        if (ch == '-' && next == '-') {
            if (commentStyle == SqlCommentStyle.MYSQL && i + 2 < len) {
                final char after = sql.charAt(i + 2);
                if (!Character.isWhitespace(after) && !Character.isISOControl(after)) {
                    return i;
                }
            }
            int j = i + 2;
            while (j < len && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') {
                j++;
            }
            return j;
        }
        if (ch == '/' && next == '/' && commentStyle == SqlCommentStyle.H2) {
            int j = i + 2;
            while (j < len && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') {
                j++;
            }
            return j;
        }
        if (ch == '/' && next == '*') {
            final boolean nested = commentStyle.nestsBlockComments();
            int j = i + 2;
            int commentDepth = 1;
            while (j + 1 < len && commentDepth > 0) {
                if (nested && sql.charAt(j) == '/' && sql.charAt(j + 1) == '*') {
                    commentDepth++;
                    j += 2;
                } else if (sql.charAt(j) == '*' && sql.charAt(j + 1) == '/') {
                    commentDepth--;
                    j += 2;
                } else {
                    j++;
                }
            }
            return commentDepth == 0 ? j : len;
        }

        return i;
    }

    private static boolean matchesKeyword(final String sql, final int offset, final String keyword) {
        final int kwLen = keyword.length();
        if (offset < 0 || offset + kwLen > sql.length()) {
            return false;
        }
        if (offset > 0 && isWordChar(sql.charAt(offset - 1))) {
            return false;
        }
        if (offset + kwLen < sql.length() && isWordChar(sql.charAt(offset + kwLen))) {
            return false;
        }
        return sql.regionMatches(true, offset, keyword, 0, kwLen);
    }

    private static boolean isWordChar(final char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
    }
}
