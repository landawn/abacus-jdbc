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

import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;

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
        // DISTINCT/TOP remain before column 0 and no column is rendered twice.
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
        // WHY: Anchor splicing to the outer SELECT (skipping any leading WITH CTE) and scan at paren depth 0
        // outside quotes/comments so a CTE or subquery referencing the same table/column cannot be mis-spliced.
        final int outerSelectEnd = findOuterSelectEnd(sql);
        final int offset = outerSelectEnd < 0 ? -1 : findOuterFromOffset(sql, outerSelectEnd, fromClause);
        if (offset < 0) {
            throw new IllegalStateException("Cannot locate the SELECT projection in: " + sql);
        }

        return new SP(sql.substring(0, offset) + suffix + sql.substring(offset), result.parameters());
    }

    private static int findOuterSelectEnd(final String sql) {
        final int len = sql.length();
        int i = skipWhitespaceAndComments(sql, 0, len);

        if (matchesKeyword(sql, i, "SELECT")) {
            return i + "SELECT".length();
        }

        if (!matchesKeyword(sql, i, "WITH")) {
            return -1;
        }

        i += "WITH".length();
        int depth = 0;
        while (i < len) {
            final int skipped = skipTokenOrComment(sql, i, len);
            if (skipped > i) {
                i = skipped;
                continue;
            }

            final char ch = sql.charAt(i);
            if (ch == '(') {
                depth++;
                i++;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
                i++;
            } else if (depth == 0 && matchesKeyword(sql, i, "SELECT")) {
                return i + "SELECT".length();
            } else {
                i++;
            }
        }

        return -1;
    }

    private static int findOuterFromOffset(final String sql, final int searchStart, final String fromClause) {
        final int len = sql.length();
        final int fromLength = fromClause.length();
        final boolean endsWithWord = isWordChar(fromClause.charAt(fromLength - 1));
        int depth = 0;
        int i = searchStart;

        while (i < len) {
            if (depth == 0 && sql.startsWith(fromClause, i)) {
                final int after = i + fromLength;
                if (!endsWithWord || after == len || !isWordChar(sql.charAt(after))) {
                    return i;
                }
            }

            final int skipped = skipTokenOrComment(sql, i, len);
            if (skipped > i) {
                i = skipped;
                continue;
            }

            final char ch = sql.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')' && depth > 0) {
                depth--;
            }
            i++;
        }

        return -1;
    }

    private static int skipWhitespaceAndComments(final String sql, int i, final int len) {
        while (i < len) {
            if (Character.isWhitespace(sql.charAt(i))) {
                i++;
                continue;
            }
            final int skipped = skipComment(sql, i, len);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            break;
        }
        return i;
    }

    private static int skipTokenOrComment(final String sql, final int i, final int len) {
        final int afterComment = skipComment(sql, i, len);
        if (afterComment > i) {
            return afterComment;
        }

        final char ch = sql.charAt(i);
        if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
            final char closing = ch == '[' ? ']' : ch;
            int j = i + 1;
            while (j < len) {
                if (sql.charAt(j) == closing) {
                    if (j + 1 < len && sql.charAt(j + 1) == closing) {
                        j += 2;
                        continue;
                    }
                    return j + 1;
                }
                j++;
            }
            return len;
        }

        if (ch == '$' && (i == 0 || !isWordChar(sql.charAt(i - 1)))) {
            return skipDollarQuotedString(sql, i, len);
        }

        return i;
    }

    /**
     * Skips a PostgreSQL dollar-quoted string literal ({@code $$...$$} or {@code $tag$...$tag$}) starting at {@code i}.
     * Positional parameter markers such as {@code $1} do not start with a valid tag character and are left untouched.
     */
    private static int skipDollarQuotedString(final String sql, final int i, final int len) {
        int j = i + 1;
        if (j >= len) {
            return i;
        }

        final char first = sql.charAt(j);
        if (first != '$') {
            if (!isDollarTagStart(first)) {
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

    private static int skipComment(final String sql, final int i, final int len) {
        if (i + 1 >= len) {
            return i;
        }

        final char ch = sql.charAt(i);
        final char next = sql.charAt(i + 1);
        if (ch == '-' && next == '-') {
            int j = i + 2;
            while (j < len && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') {
                j++;
            }
            return j;
        }
        if (ch == '/' && next == '*') {
            int j = i + 2;
            int commentDepth = 1;
            while (j + 1 < len && commentDepth > 0) {
                if (sql.charAt(j) == '/' && sql.charAt(j + 1) == '*') {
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
