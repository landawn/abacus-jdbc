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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SequencedCollection;
import java.util.function.Function;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.DollarQuoteMode;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.StringEscapes;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;

/** Renders mapped DAO and join columns with the caller's requested labels, in encounter order. */
final class MappedSelect {
    private static final String SELECT_PREFIX = "SELECT ";

    private MappedSelect() {
    }

    /** Selects one column, labelled with {@code name} when it resolves to a property spelled differently. */
    static SqlBuilder column(final Dsl dsl, final BeanInfo bean, final String name) {
        return column(dsl, name, canonicalName(bean, name));
    }

    private static SqlBuilder column(final Dsl dsl, final String name, final String canonical) {
        return canonical == null || canonical.equals(name) ? dsl.select(name) : dsl.select(Map.of(canonical, name));
    }

    /**
     * Applies the table mapping before the query predicates. Ordered projections need no extra copy
     * unless the SQL builder needs a different property spelling.
     *
     * <p>{@code from} adds only the FROM clause and may be applied several times (to render a projection
     * that mixes raw expressions with relabelled properties column by column), so it must be side-effect
     * free. {@code finish} appends the predicates and builds the statement; it is
     * applied exactly once. A mixed projection that cannot be spliced unambiguously into the rendered SQL
     * fails with {@link IllegalStateException}.</p>
     */
    static SP build(final Dsl dsl, final BeanInfo bean, final Collection<String> names, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        // A second iterator over an unordered collection can yield a different prefix. Mixing
        // that prefix with this iterator's remaining names can duplicate or omit columns.
        final int size = names.size();
        String[] requestedNames = size < 2 || names instanceof SequencedCollection<?> ? null : new String[size];
        String[] canonicalNames = null;
        boolean hasUnmapped = false;
        int index = 0;

        for (final String name : names) {
            final String canonical = canonicalName(bean, name);
            if (canonical == null) {
                // A raw expression anywhere in the projection precludes a canonical-name map.
                hasUnmapped = true;
            }

            if (canonicalNames == null && canonical != null && !canonical.equals(name)) {
                if (size == 1) {
                    return finish.apply(from.apply(column(dsl, name, canonical)));
                }

                // Before the first mismatch, the original spelling works for both raw expressions
                // and mapped properties. Reuse it rather than resolving the earlier names again.
                if (requestedNames == null) {
                    requestedNames = new String[size];
                    final Iterator<String> earlier = names.iterator();
                    for (int prev = 0; prev < index; prev++) {
                        requestedNames[prev] = earlier.next();
                    }
                }
                canonicalNames = requestedNames.clone();
            }

            if (requestedNames != null) {
                requestedNames[index] = name;
            }
            if (canonicalNames != null) {
                canonicalNames[index] = canonical;
            }

            index++;
        }

        if (canonicalNames == null) {
            return finish.apply(from.apply(requestedNames == null ? dsl.select(names) : dsl.select(requestedNames)));
        }

        return hasUnmapped ? mixed(dsl, requestedNames, canonicalNames, from, finish) : withAliases(dsl, requestedNames, canonicalNames, from, finish);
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
            if (aliases.put(canonical, requestedNames[i]) != null) {
                return mixed(dsl, requestedNames, canonicalNames, from, finish);
            }
        }

        return finish.apply(from.apply(dsl.select(aliases)));
    }

    /**
     * Renders a projection that cannot be expressed as a map, including raw expressions and repeated
     * properties with different labels. The DSL controls quoting and qualification. Only the first
     * column is combined with the predicate, so {@code finish} binds its parameters exactly once.
     */
    private static SP mixed(final Dsl dsl, final String[] requestedNames, final String[] canonicalNames, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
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
        // DISTINCT/TOP remain before column 0. Only conflicting quote boundaries need an extra render.
        final StringBuilder suffix = new StringBuilder();
        for (int i = 1; i < requestedNames.length; i++) {
            final String part = from.apply(column(dsl, requestedNames[i], canonicalNames[i])).build().query();
            if (!part.startsWith(SELECT_PREFIX) || part.length() < SELECT_PREFIX.length() + fromLength || !part.endsWith(fromClause)) {
                throw new IllegalStateException("Unexpected SELECT clause generated for column '" + requestedNames[i] + "': " + part);
            }
            suffix.append(", ").append(part, SELECT_PREFIX.length(), part.length() - fromLength);
        }

        final String firstName = requestedNames[0];
        final SP result = finish.apply(from.apply(column(dsl, firstName, canonicalNames[0])));
        final String sql = result.query();
        final SqlDialect.ProductInfo productInfo = dsl.sqlDialect() == null ? null : dsl.sqlDialect().productInfo();
        final SqlScanDialect scanDialect = SqlScanDialect.of(productInfo);
        int offset = findOuterFromOffset(sql, fromClause, scanDialect);
        if (productInfo == null && (offset < 0 || (hasDialectSpecificQuotes(firstName) && !endsWithFirstColumn(sql, offset, firstName)))) {
            // The default scanner cannot tell if E'path\' ends here, q'[...]' is an Oracle
            // literal, /* a /* b */ */ is nested or [...] is an array. Verify the entire column,
            // including any mappings, without re-evaluating the predicate or opening a connection to inspect metadata.
            final String first = from.apply(column(dsl, firstName, canonicalNames[0])).build().query();
            offset = resolveUnconfiguredProjection(sql, fromClause, first, offset);
        }
        // MySQL's session sql_mode can turn off backslash escapes. H2 uses standard quotes
        // even after E, but a portable projection can contain PostgreSQL escape strings.
        // If the scans disagree, use the rendered first column to locate the actual FROM.
        final boolean h2Escape = scanDialect.commentStyle() == SqlCommentStyle.H2 && JdbcCodeGenerationUtil.mayHaveEscapedEString(sql);
        if (h2Escape || scanDialect.escapes() == StringEscapes.MYSQL && sql.indexOf('\\') >= 0) {
            final SqlScanDialect other = scanDialect.withEscapes(h2Escape ? StringEscapes.E_PREFIX : StringEscapes.STANDARD);
            final int alternative = findOuterFromOffset(sql, fromClause, other);
            if (offset < 0) {
                offset = alternative;
            } else if (alternative >= 0 && alternative != offset) {
                // Only ambiguous scans need another render. A mapped property can be qualified,
                // renamed and aliased, so its Java name cannot identify the true projection end.
                final String first = from.apply(column(dsl, firstName, canonicalNames[0])).build().query();
                final int length = first.length() - SELECT_PREFIX.length() - fromLength;
                final boolean primaryMatch = followsProjection(sql, offset, first, length);
                final boolean otherMatch = followsProjection(sql, alternative, first, length);
                if (otherMatch && !primaryMatch) {
                    offset = alternative;
                } else if (!h2Escape && primaryMatch == otherMatch) {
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

        // Reuse the projection buffer instead of copying the SQL prefix and predicate into substrings.
        suffix.ensureCapacity(sql.length() + suffix.length());
        suffix.insert(0, sql, 0, offset).append(sql, offset, sql.length());
        return new SP(suffix.toString(), result.parameters());
    }

    /**
     * Whether the text before {@code offset} is the first column exactly as written, or followed by the quoted label the
     * default builders add when they render a raw expression differently ({@code expr AS "expr"}). The text or label must
     * also be the unique occurrence in the statement, so an identical projection earlier or later still requires a full check.
     */
    private static boolean endsWithFirstColumn(final String sql, final int offset, final String firstName) {
        if (offset <= 0) {
            return false;
        }
        final int start = offset - firstName.length();
        // Enforce the same whitespace boundary as followsProjection and uniqueness so suffixes or CTE decoys cannot skip verification.
        if (!firstName.isEmpty() && start > 0 && Character.isWhitespace(sql.charAt(start - 1)) && sql.startsWith(firstName, start)
                && sql.indexOf(firstName) == start && sql.indexOf(firstName, start + 1) < 0) {
            return true;
        }

        // Comparing only the expression almost never matched: the builders lower-case keywords and add this label, so
        // the first column was rendered once more on every query build.
        final char quote = sql.charAt(offset - 1);
        if (quote != '"' && quote != '`') {
            return false;
        }
        final String stripped = strip(firstName);
        if (hasLeadingQuantifier(stripped)) {
            return false;
        }
        return endsWithLabel(sql, offset, quote, firstName) || (stripped.length() != firstName.length() && endsWithLabel(sql, offset, quote, stripped));
    }

    private static boolean endsWithLabel(final String sql, final int offset, final char quote, final String label) {
        if (label.isEmpty()) {
            return false;
        }
        final String quoteText = String.valueOf(quote);
        final String alias = " AS " + quote + label.replace(quoteText, quoteText + quoteText) + quote;
        final int start = offset - alias.length();
        return start > 0 && sql.startsWith(alias, start) && sql.indexOf(alias) == start && sql.indexOf(alias, start + 1) < 0;
    }

    // The builders strip Unicode spaces such as U+3000 from a label, not only whitespace.
    private static String strip(final String name) {
        int start = 0;
        int end = name.length();
        while (start < end && isSpace(name.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(name.charAt(end - 1))) {
            end--;
        }
        return name.substring(start, end);
    }

    private static boolean isSpace(final char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    // The label then omits DISTINCT, DISTINCTROW or ALL. Such an expression is verified by rendering it instead.
    private static boolean hasLeadingQuantifier(final String label) {
        return matchesKeyword(label, 0, "DISTINCT") || matchesKeyword(label, 0, "DISTINCTROW") || matchesKeyword(label, 0, "ALL");
    }

    private static boolean hasDialectSpecificQuotes(final String expression) {
        return expression.indexOf('$') >= 0 || expression.indexOf('[') >= 0 || expression.contains("\\'") || expression.contains("\\\"")
                || expression.contains("q'") || expression.contains("Q'");
    }

    private static int resolveUnconfiguredProjection(final String sql, final String fromClause, final String first, final int scanned) {
        final int length = first.length() - SELECT_PREFIX.length() - fromClause.length();
        if (followsProjection(sql, scanned, first, length)) {
            return scanned;
        }
        // A text search alone would accept an unclosed expression or splice into an identical
        // SELECT inside DISTINCT ON. Require a top-level FROM under the alternative reading.
        for (final SqlScanDialect candidate : SqlScanDialect.ALTERNATIVES) {
            final int offset = findOuterFromOffset(sql, fromClause, candidate);
            if (followsProjection(sql, offset, first, length)) {
                return offset;
            }
        }
        return -1;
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
                i = skipQuotedToken(sql, i, len, escapes, SqlCommentStyle.MYSQL);
                if (i > len) {
                    return false;
                }
            } else {
                // Call skipSqlComment directly so an unterminated /* comment (< 0) marks this tail unbalanced.
                final int after = JdbcCodeGenerationUtil.skipSqlComment(sql, i, SqlCommentStyle.MYSQL, -1);
                if (after < 0) {
                    return false;
                }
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

    private enum Brackets {
        AUTO, IDENTIFIERS, ARRAYS
    }

    private record SqlScanDialect(SqlCommentStyle commentStyle, Brackets brackets, DollarQuoteMode dollarQuoteMode, StringEscapes escapes) {
        private static final SqlScanDialect UNSPECIFIED = new SqlScanDialect(SqlCommentStyle.FLAT_BLOCKS, Brackets.AUTO, DollarQuoteMode.FULL);
        private static final SqlScanDialect[] ALTERNATIVES = { new SqlScanDialect(SqlCommentStyle.H2, Brackets.ARRAYS, DollarQuoteMode.UNTAGGED_ONLY),
                new SqlScanDialect(SqlCommentStyle.MYSQL, Brackets.ARRAYS, DollarQuoteMode.NONE),
                new SqlScanDialect(SqlCommentStyle.ORACLE, Brackets.ARRAYS, DollarQuoteMode.NONE),
                new SqlScanDialect(SqlCommentStyle.SQLITE, Brackets.IDENTIFIERS, DollarQuoteMode.NONE),
                new SqlScanDialect(SqlCommentStyle.SNOWFLAKE, Brackets.ARRAYS, DollarQuoteMode.UNTAGGED_ONLY),
                new SqlScanDialect(SqlCommentStyle.FLAT_BLOCKS, Brackets.ARRAYS, DollarQuoteMode.FULL) };

        private SqlScanDialect(final SqlCommentStyle comments, final Brackets brackets, final DollarQuoteMode dollars) {
            this(comments, brackets, dollars,
                    comments == SqlCommentStyle.FLAT_BLOCKS && dollars != DollarQuoteMode.FULL ? StringEscapes.STANDARD : comments.escapes);
        }

        static SqlScanDialect of(final SqlDialect.ProductInfo productInfo) {
            if (productInfo == null) {
                return UNSPECIFIED;
            }
            final boolean bracketIdentifiers = productInfo.isSQLite() || productInfo.isSQLServer() || SqlIdentifierUtil.usesBracketQuotes(productInfo.name());
            return new SqlScanDialect(SqlCommentStyle.of(productInfo), bracketIdentifiers ? Brackets.IDENTIFIERS : Brackets.ARRAYS,
                    DollarQuoteMode.of(productInfo));
        }

        SqlScanDialect withEscapes(final StringEscapes mode) {
            return new SqlScanDialect(commentStyle, brackets, dollarQuoteMode, mode);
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
     * offset of the first top-level occurrence of {@code fromClause} that ends a projection.
     * The {@code FROM} in {@code IS [NOT] DISTINCT FROM} belongs to the comparison.</p>
     */
    private static int scanOuter(final String sql, final int start, final int initialPrevStart, final int initialPrevEnd, final String fromClause,
            final SqlScanDialect dialect) {
        final int len = sql.length();
        final int fromLength = fromClause == null ? 0 : fromClause.length();
        final boolean endsWithWord = fromClause != null && isWordChar(fromClause.charAt(fromLength - 1));
        final SqlCommentStyle commentStyle = dialect.commentStyle();
        final Brackets brackets = dialect.brackets();
        final DollarQuoteMode dollarQuoteMode = dialect.dollarQuoteMode();
        final int lastHsqlCarriageReturn = commentStyle.lastHsqlCarriageReturn(sql);

        int i = start;
        int depth = 0;
        int arrayDepth = 0;
        int thirdLastToken = -1;
        int secondLastToken = -1;
        int previousTokenStart = initialPrevStart;
        int previousTokenEnd = initialPrevEnd;

        while (i < len) {
            if (fromClause != null && depth == 0 && arrayDepth == 0 && sql.startsWith(fromClause, i)) {
                final int after = i + fromLength;
                // In "id IS DISTINCT FROM items.id" even the table name matches the FROM clause.
                final boolean comparison = matchesKeyword(sql, previousTokenStart, "DISTINCT") && (matchesKeyword(sql, secondLastToken, "IS")
                        || matchesKeyword(sql, secondLastToken, "NOT") && matchesKeyword(sql, thirdLastToken, "IS"));
                if (!comparison && (!endsWithWord || after == len || !isWordChar(sql.charAt(after)))) {
                    return i;
                }
            }

            final char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }

            final int afterComment = skipComment(sql, i, len, commentStyle, lastHsqlCarriageReturn);
            if (afterComment > i) {
                i = afterComment;
                continue;
            }

            thirdLastToken = secondLastToken;
            secondLastToken = previousTokenStart;

            // A SQLite bind name can contain unmatched quotes, comment markers and '(' in its suffix.
            final int parameterEnd = commentStyle == SqlCommentStyle.SQLITE ? JdbcCodeGenerationUtil.skipSqliteParameter(sql, i) : i;
            if (parameterEnd > i) {
                previousTokenStart = i;
                previousTokenEnd = parameterEnd;
                i = parameterEnd;
            } else if (ch == '(') {
                depth++;
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
                previousTokenStart = i;
                previousTokenEnd = ++i;
            } else if (ch == '[' && (brackets == Brackets.ARRAYS || arrayDepth > 0 || (brackets == Brackets.AUTO && JdbcCodeGenerationUtil
                    .startsArrayExpression(sql, i, previousTokenStart, previousTokenEnd, commentStyle, false, lastHsqlCarriageReturn, dollarQuoteMode)))) {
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
                final int end = skipQuotedToken(sql, i, len, dialect.escapes(), commentStyle);
                previousTokenStart = i;
                previousTokenEnd = end;
                i = end;
            } else if (ch == '#' && sql.startsWith("#{", i)) {
                final int end = JdbcCodeGenerationUtil.findHashParameterEnd(sql, i);
                if (end < 0) {
                    return -1;
                }
                previousTokenStart = i;
                i = end + 1;
                previousTokenEnd = i;
            } else if (isWordChar(ch)) {
                final int end = ch == '$' ? JdbcCodeGenerationUtil.skipDollarQuotedString(sql, i, dollarQuoteMode, commentStyle)
                        : commentStyle == SqlCommentStyle.ORACLE ? JdbcCodeGenerationUtil.skipOracleQQuotedString(sql, i, len) : i;
                if (end < 0) {
                    return -1; // An unclosed literal leaves no unambiguous FROM boundary.
                } else if (end > i) {
                    previousTokenStart = i;
                    previousTokenEnd = end;
                    i = end;
                    continue;
                }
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
        final int lastHsqlCarriageReturn = commentStyle.lastHsqlCarriageReturn(sql);
        while (i < len) {
            if (Character.isWhitespace(sql.charAt(i))) {
                i++;
                continue;
            }
            final int skipped = skipComment(sql, i, len, commentStyle, lastHsqlCarriageReturn);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            break;
        }
        return i;
    }

    private static int skipQuotedToken(final String sql, final int i, final int len, final StringEscapes escapes, final SqlCommentStyle commentStyle) {
        final int end = JdbcCodeGenerationUtil.findSqlQuotedTokenEnd(sql, i, escapes, commentStyle);
        // Distinguish a missing delimiter from one at the very end when resolving conflicting MySQL scans.
        return end < 0 ? len + 1 : end + 1;
    }

    private static int skipComment(final String sql, final int i, final int len, final SqlCommentStyle commentStyle, final int lastHsqlCarriageReturn) {
        final int end = JdbcCodeGenerationUtil.skipSqlComment(sql, i, commentStyle, lastHsqlCarriageReturn);
        return end < 0 ? len : end;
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
