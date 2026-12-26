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

import java.util.BitSet;
import java.util.Locale;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.StringEscapes;

/**
 * Preserves dialect-specific SQL literals across the query builder and named parameter parser.
 * The caller scans the original SQL and uses its original offsets until the next rewritten token.
 */
final class DaoSqlLiterals {
    private static final String UESCAPE = "UESCAPE";

    private DaoSqlLiterals() {
    }

    /**
     * Where the scanned text is rendered. {@code COLUMN} and {@code UPPER_COLUMN} are projections whose prefixes follow the
     * builder's lower- or upper-case naming policy; {@code TABLE} is a table or join entity; {@code PREDICATE} and
     * {@code NAMED_FRAGMENT} are condition text; {@code RAW_QUERY} is a subquery the builder embeds verbatim.
     */
    enum LiteralContext {
        COLUMN, UPPER_COLUMN, TABLE, PREDICATE, NAMED_FRAGMENT, RAW_QUERY;

        /** Returns {@code true} for a name or projection, where comments are not skipped between string segments. */
        boolean isIdentifierOrProjection() {
            return this == COLUMN || this == UPPER_COLUMN || this == TABLE;
        }
    }

    // The named parser treats a quote after an odd run of backslashes as escaped, even
    // where the database reads it as a closing quote or the first half of a doubled quote.
    private static boolean hasBackslashBeforeQuote(final CharSequence sql, final int start, final int closing) {
        for (int i = start + 1; i < closing; i++) {
            if (sql.charAt(i) == '\\' && (++i == closing || sql.charAt(i) == '\'')) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the rewrite of an H2 or HSQLDB string whose first segment (or HSQLDB character-set introducer) starts at
     * {@code tokenStart}, covering its adjacent segments and any {@code UESCAPE} clause (and, in a column, a trailing bare
     * alias). H2 and HSQLDB join adjacent string segments before decoding them, and inserting a prefix partway through a
     * chain breaks typed literals such as {@code DATE '2024-' '01-01'}, so the whole chain becomes one literal.
     *
     * @param sql the SQL text
     * @param tokenStart the index of the first segment's opening quote, or of an HSQLDB {@code _charset} introducer
     * @param column whether the text is a name or projection, where comments are not skipped
     * @param style {@link SqlCommentStyle#H2} or {@link SqlCommentStyle#HSQLDB}
     * @param lastCr the HSQLDB line-comment carriage-return hint, or {@code -1}
     * @return the chain to rewrite, or {@code null} if the named parser already reads it correctly, it has another
     *         prefix, its first segment is unterminated, or it must be left for the database to reject
     * @throws IllegalArgumentException if H2 segments are separated by text that does not join them, or a later segment
     *         is unterminated
     */
    static StringChain stringChain(final String sql, final int tokenStart, final boolean column, final SqlCommentStyle style, final int lastCr) {
        final int start;
        if (sql.charAt(tokenStart) == '_') {
            // HSQLDB allows a character-set introducer, optionally schema-qualified. Consume
            // it and its literal as one token so intervening comments cannot split a rewrite.
            start = nextToken(sql, charsetEnd(sql, tokenStart), column, style, lastCr);
            if (start == sql.length() || sql.charAt(start) != '\'') {
                return null;
            }
        } else {
            start = tokenStart;
        }
        final int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, start, style);
        if (closing < 0) {
            return null; // Let the outer scan handle an unterminated quote.
        }
        final boolean escaped = style == SqlCommentStyle.H2 && JdbcCodeGenerationUtil.hasEscapePrefix(sql, start);
        // The N in a qualified HSQLDB character-set name (_PUBLIC.N'...') belongs to the name.
        final boolean national = tokenStart == start && start > 0 && (sql.charAt(start - 1) == 'n' || sql.charAt(start - 1) == 'N')
                && (start == 1 || !Character.isJavaIdentifierPart(sql.codePointBefore(start - 1)));
        if (tokenStart == start && !escaped && !national && start > 0 && Character.isJavaIdentifierPart(sql.codePointBefore(start))
                && !followsKeyword(sql, start)) {
            return null; // a different prefix, such as X for binary data
        }

        boolean rewrite = hasBackslashBeforeQuote(sql, start, closing);
        int last = closing;
        int next = afterString(sql, last, column, style, lastCr);
        while (next >= 0 && next < sql.length() && sql.charAt(next) == '\'') {
            last = closingQuote(sql, next, style);
            rewrite |= hasBackslashBeforeQuote(sql, next, last);
            next = afterString(sql, last, column, style, lastCr);
        }
        if (next < 0) {
            throw new IllegalArgumentException("Invalid separator between H2 string literals");
        }

        int end = last;
        char unicodeEscape = 0;
        if (start >= 2 && sql.regionMatches(true, start - 2, "U&", 0, 2) && (start == 2 || !Character.isJavaIdentifierPart(sql.codePointBefore(start - 2)))) {
            unicodeEscape = '\\';
            if (startsEscapeClause(sql, next)) {
                final int marker = nextToken(sql, next + UESCAPE.length(), column, style, lastCr);
                if (isValidUnicodeEscapeLiteral(sql, marker, style)) {
                    unicodeEscape = sql.charAt(marker + 1);
                    end = marker + 2;
                    // An explicit default escape can be omitted. A prefix on its argument is invalid.
                    rewrite |= unicodeEscape == '\\';
                } else if (marker < sql.length() && sql.charAt(marker) == '\'') {
                    // Leave malformed/doubled-quote or invalid-character UESCAPE literals for the database to reject.
                    return null;
                }
            }
        } else if (style == SqlCommentStyle.HSQLDB && startsEscapeClause(sql, next)
                && sql.startsWith("'", nextToken(sql, next + UESCAPE.length(), column, style, lastCr))) {
            // HSQLDB has no E strings, so the rewrite is a U& literal. A UESCAPE clause after any other
            // string is a syntax error, but it would apply to that U& literal and change its value.
            return null;
        }

        if (!rewrite || escapesBackslash(sql, start, closing, last, unicodeEscape, column, style, lastCr)) {
            return null;
        }

        final int prefixStart;
        if (column && unicodeEscape != 0) {
            // Match the builder's naming policy for both U& and UESCAPE. Changing the case
            // of either can make the builder add the entire expression as a second alias.
            prefixStart = start - 2;
            if (end != last) {
                next = nextToken(sql, end + 1, true, style, lastCr);
            }
        } else {
            prefixStart = escaped || national ? start - 1 : tokenStart;
        }

        final String alias = column && next < sql.length() ? bareAlias(sql, prefixStart, next, style, unicodeEscape != 0 && end == last) : null;
        if (alias != null) {
            end = sql.length() - 1;
        }
        return new StringChain(prefixStart, start, closing, last, end, escaped, unicodeEscape, style, lastCr, alias);
    }

    private static boolean startsEscapeClause(final String sql, final int start) {
        if (!sql.regionMatches(true, start, UESCAPE, 0, UESCAPE.length())) {
            return false;
        }
        // SQL keywords fold only ASCII letters (so U+017F 'ſ' must not match 'S') and cannot run into
        // another identifier part. Leave non-ASCII or glued tokens intact across all dialects.
        final int end = start + UESCAPE.length();
        for (int i = start; i < end; i++) {
            if (sql.charAt(i) >= 128) {
                return false;
            }
        }
        return end < sql.length() && !Character.isJavaIdentifierPart(sql.codePointAt(end));
    }

    // Validates a standalone single-character SQL UESCAPE literal, rejecting doubled apostrophes ('''', '\''', '#''b')
    // and disallowed escape characters (quotes, '+', whitespace, hex digits, or surrogates).
    private static boolean isValidUnicodeEscapeLiteral(final String sql, final int marker, final SqlCommentStyle style) {
        if (marker + 2 >= sql.length() || sql.charAt(marker) != '\'' || sql.charAt(marker + 2) != '\''
                || (marker + 3 < sql.length() && sql.charAt(marker + 3) == '\'')) {
            return false;
        }
        final char ch = sql.charAt(marker + 1);
        return ch != '\'' && ch != '"' && ch != '+' && !((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F'))
                && !Character.isSurrogate(ch) && !isSqlWhitespace(ch, style);
    }

    // Only normalize an alias if the whole column is a literal followed by one unquoted
    // identifier, optionally introduced by AS. Let the database fold the identifier's case.
    private static String bareAlias(final String sql, final int prefixStart, final int next, final SqlCommentStyle style, final boolean acceptsEscapeClause) {
        // HSQLDB accepts separators such as NEL around AS that the builder can read as part of the alias.
        // Match ASCII AS explicitly so Unicode case folding cannot turn a\u017F into AS.
        final boolean explicit = style == SqlCommentStyle.HSQLDB && next + 2 < sql.length() && (sql.charAt(next) == 'a' || sql.charAt(next) == 'A')
                && (sql.charAt(next + 1) == 's' || sql.charAt(next + 1) == 'S') && isSqlWhitespace(sql.charAt(next + 2), style);
        final int start = explicit ? nextToken(sql, next + 2, true, style, -1) : next;
        if (start == sql.length() || (!Character.isLetter(sql.codePointAt(start)) && sql.charAt(start) != '_')) {
            return null;
        }
        boolean ascii = true;
        int end = start;
        while (end < sql.length()) {
            final int cp = sql.codePointAt(end);
            // H2 permits combining marks after the first character of an identifier.
            if (style == SqlCommentStyle.H2 ? !Character.isJavaIdentifierPart(cp) : cp != '_' && cp != '$' && !Character.isLetterOrDigit(cp)) {
                break;
            }
            ascii &= cp < 128;
            end += Character.charCount(cp);
        }
        for (int i = end; i < sql.length(); i++) {
            if (!isSqlWhitespace(sql.charAt(i), style)) {
                return null;
            }
        }
        for (int i = 0; i < prefixStart; i++) {
            if (!isSqlWhitespace(sql.charAt(i), style)) {
                return null;
            }
        }
        final String suffix = sql.substring(start, end);
        // Unicode case folding can mistake an identifier containing a long s for AS or ASC.
        // After an explicit escape clause, UESCAPE can itself be the alias.
        if (!explicit && ascii && (suffix.equalsIgnoreCase("ASC") || suffix.equalsIgnoreCase("DESC") || suffix.equalsIgnoreCase("AS")
                || acceptsEscapeClause && suffix.equalsIgnoreCase(UESCAPE))) {
            return null;
        }
        return suffix;
    }

    private static int charsetEnd(final String sql, final int start) {
        int i = start + 1;
        while (i < sql.length() && Character.isJavaIdentifierPart(sql.charAt(i))) {
            i++;
        }
        if (i < sql.length() && sql.charAt(i) == '.') {
            i++;
            while (i < sql.length() && Character.isJavaIdentifierPart(sql.charAt(i))) {
                i++;
            }
        }
        return i;
    }

    private static int closingQuote(final String sql, final int start, final SqlCommentStyle style) {
        final int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, start, style);
        if (closing < 0) {
            throw new IllegalArgumentException("Unclosed adjacent string literal");
        }
        return closing;
    }

    // With a custom UESCAPE, a backslash after a lone escape character is an invalid escape
    // sequence that the database rejects. Encoding that backslash as another escape sequence
    // would complete the first one and run the statement, so leave such a chain unchanged.
    private static boolean escapesBackslash(final String sql, int start, int closing, final int lastClosing, final char escape, final boolean column,
            final SqlCommentStyle style, final int lastCr) {
        if (escape == 0 || escape == '\\') {
            return false;
        }
        boolean pending = false;
        while (true) {
            // The database joins the segments before it decodes them.
            for (int j = start + 1; j < closing; j++) {
                final char c = sql.charAt(j);
                if (pending) {
                    if (c == '\\') {
                        return true;
                    }
                    pending = false; // a doubled escape character or the start of a code point
                } else if (c == escape) {
                    pending = true;
                }
            }
            if (closing == lastClosing) {
                return false;
            }
            start = nextToken(sql, closing + 1, column, style, lastCr);
            closing = closingQuote(sql, start, style);
        }
    }

    // PostgreSQL and its derivatives join string segments separated by whitespace that contains a
    // newline. PostgreSQL and DuckDB also accept line comments there, CockroachDB does not. Each
    // continuation is read with the escape rules of the first segment and cannot have its own
    // prefix. Returns the quote that opens the next segment, or -1 if the string ends here.
    private static int continuation(final String sql, int index, final boolean column, final SqlCommentStyle style) {
        final boolean cockroach = style == SqlCommentStyle.COCKROACHDB;
        boolean newline = false;
        while (index < sql.length()) {
            final char ch = sql.charAt(index);
            if (ch == '\n' || ch == '\r' && !cockroach) {
                newline = true;
                index++;
            } else if (ch == ' ' || ch == '\t' || ch == '\f' || ch == '\r' || ch == 0x0B && !cockroach) {
                index++;
            } else if (ch == '-' && !column && !cockroach && sql.startsWith("--", index)) {
                // A column expression rejects comments once the outer scan reaches them.
                while (index < sql.length() && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') {
                    index++;
                }
            } else {
                break;
            }
        }
        return newline && index < sql.length() && sql.charAt(index) == '\'' ? index : -1;
    }

    /**
     * Returns the closing quote of the last segment of a PostgreSQL escape string ({@code E'...'}) whose first
     * segment closes at {@code closing}, or {@code -1} if a continuation is unterminated. The continuations are
     * read with backslash escapes as well. No rewrite is needed: the named parser already reads every backslash
     * escape, and joining the segments could change an octal or hexadecimal escape that ends one of them.
     */
    static int escapeStringEnd(final String sql, final int closing, final boolean column, final SqlCommentStyle style) {
        int last = closing;
        for (int next = continuation(sql, last + 1, column, style); next >= 0; next = continuation(sql, last + 1, column, style)) {
            last = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, next, StringEscapes.MYSQL);
            if (last < 0) {
                return -1;
            }
        }
        return last;
    }

    /**
     * Returns the rewrite of a PostgreSQL plain, national or {@code U&} string whose first segment spans
     * {@code quote..closing}, including its newline-separated continuations and any {@code UESCAPE} clause, or
     * {@code null} if the named parser already reads the whole string correctly (or it has another prefix, or a
     * continuation is unterminated). Rewriting one segment alone would change how the database reads the next
     * one, or end the continuation, so the whole string becomes a single literal. A national string that needs an
     * escape string becomes a cast to {@code CHAR(n)}. CockroachDB national strings are not rewritten.
     */
    static StringChain continuedString(final String sql, final int quote, final int closing, final boolean column, final SqlCommentStyle style) {
        final boolean unicode = quote >= 2 && sql.regionMatches(true, quote - 2, "U&", 0, 2)
                && (quote == 2 || !Character.isJavaIdentifierPart(sql.codePointBefore(quote - 2)));
        // As for H2, re-render the U& of a column to match the builder's naming policy.
        final int prefixStart = unicode ? (column ? quote - 2 : quote) : plainStringStart(sql, quote);
        if (prefixStart < 0) {
            return null; // an escape string or another prefix, such as B or X
        }
        if (!unicode && prefixStart < quote && style == SqlCommentStyle.COCKROACHDB) {
            // CockroachDB documents no N'...' strings. Leave one to the database rather than
            // guess its type. The named parser can then still hide a later binding in it.
            return null;
        }

        boolean rewrite = hasBackslashBeforeQuote(sql, quote, closing);
        int last = closing;
        for (int next = continuation(sql, last + 1, column, style); next >= 0; next = continuation(sql, last + 1, column, style)) {
            last = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, next, StringEscapes.STANDARD);
            if (last < 0) {
                return null; // Let the outer scan handle an unterminated quote.
            }
            rewrite |= hasBackslashBeforeQuote(sql, next, last);
        }

        int end = last;
        char unicodeEscape = 0;
        if (unicode) {
            // PostgreSQL decodes Unicode escapes after joining the segments, like H2 and HSQLDB.
            unicodeEscape = '\\';
            final int next = nextToken(sql, last + 1, column, style, -1);
            if (startsEscapeClause(sql, next)) {
                final int marker = nextToken(sql, next + UESCAPE.length(), column, style, -1);
                if (isValidUnicodeEscapeLiteral(sql, marker, style)) {
                    unicodeEscape = sql.charAt(marker + 1);
                    end = marker + 2;
                    rewrite |= unicodeEscape == '\\';
                } else if (marker < sql.length() && sql.charAt(marker) == '\'') {
                    return null;
                }
            }
        }
        if (!rewrite || escapesBackslash(sql, quote, closing, last, unicodeEscape, column, style, -1)) {
            return null;
        }
        return new StringChain(prefixStart, quote, closing, last, end, false, unicodeEscape, style, -1, null);
    }

    // Use the same separators in the outer scanner and in lookahead. Otherwise each segment
    // following a nonbreaking space can start another scan to the end of the same string chain.
    static boolean isSqlWhitespace(final char ch, final SqlCommentStyle style) {
        if (style == SqlCommentStyle.H2) {
            return ch <= ' ' || Character.isSpaceChar(ch);
        }
        if (style != SqlCommentStyle.HSQLDB) {
            return Character.isWhitespace(ch);
        }
        // HSQLDB includes Unicode space characters, NEL and U+180E, but rejects U+001C..U+001F.
        return ch >= '\t' && ch <= '\r' || ch == 0x85 || ch == 0x180E || Character.isSpaceChar(ch);
    }

    static boolean maySplitH2Strings(final String sql) {
        final int first = sql.indexOf('\'');
        return first >= 0 && (sql.indexOf("--", first) >= 0 || sql.indexOf('\u00a0', first) >= 0 || sql.indexOf('\u2007', first) >= 0
                || sql.indexOf('\u202f', first) >= 0);
    }

    /**
     * Returns the index of the next token after a string's closing quote, past whitespace and (outside a column)
     * comments, or {@code -1} for a pair of separate H2 string tokens. H2 permits nonbreaking spaces and dash comments
     * before UESCAPE or an alias, but only joins segments across Java whitespace and slash comments. Flattening the gap
     * to a space could turn invalid SQL into a match.
     *
     * @param sql the SQL text
     * @param closing the index of the closing quote
     * @param column whether comments are kept (not skipped)
     * @param style the comment style
     * @param lastCr the HSQLDB line-comment carriage-return hint, or {@code -1}
     * @return the next token index ({@code sql.length()} at the end), or {@code -1} as described
     */
    static int afterString(final String sql, final int closing, final boolean column, final SqlCommentStyle style, final int lastCr) {
        final int next = nextToken(sql, closing + 1, column, style, lastCr);
        if (style == SqlCommentStyle.H2 && next < sql.length() && sql.charAt(next) == '\'') {
            for (int i = closing + 1; i < next;) {
                final char ch = sql.charAt(i);
                if (ch == '/') {
                    // The entire interval was consumed by nextToken, so this starts a comment.
                    i = JdbcCodeGenerationUtil.skipSqlComment(sql, i, style, lastCr);
                } else if (Character.isWhitespace(ch)) {
                    i++;
                } else {
                    return -1;
                }
            }
        }
        return next;
    }

    private static int nextToken(final String sql, int index, final boolean column, final SqlCommentStyle style, final int lastCr) {
        while (index < sql.length()) {
            final char ch = sql.charAt(index);
            if (isSqlWhitespace(ch, style)) {
                index++;
            } else if (!column && (ch == '/' || ch == '-')) {
                final int end = JdbcCodeGenerationUtil.skipSqlComment(sql, index, style, lastCr);
                if (end <= index) {
                    break;
                }
                index = end;
            } else {
                break;
            }
        }
        return index;
    }

    /** Only allocated for a chain that needs rewriting. The closing and end offsets are inclusive. */
    record StringChain(int prefixStart, int firstQuote, int firstClosing, int lastClosing, int end, boolean escaped, char unicodeEscape, SqlCommentStyle style,
            int lastCr, String alias) {
        void appendTo(final StringBuilder result, final String sql, final LiteralContext context) {
            if (sql.charAt(prefixStart) == '_') {
                // A character-set introducer must be followed by a plain string, never U&.
                // Keep the introducer and decode the doubled slashes after parameter parsing.
                result.append("REPLACE(").append(sql, prefixStart, charsetEnd(sql, prefixStart));
                appendTo(result, sql, firstQuote, context, true);
                result.append(", '\\\\', CHAR(92))");
            } else {
                appendLiteral(result, sql, context);
            }
            if (alias != null) {
                result.append(" AS ").append(alias);
            }
        }

        private void appendLiteral(final StringBuilder result, final String sql, final LiteralContext context) {
            separatePrefix(result, sql, prefixStart);
            if (unicodeEscape != 0 && prefixStart < firstQuote) {
                result.append(context == LiteralContext.UPPER_COLUMN ? "U&" : "u&");
            }
            if (unicodeEscape == 0 && !escaped && firstClosing != lastClosing) {
                // Joining can remove the only quote after an odd backslash. In particular, H2
                // accepts JSON '"a\' 'nb"' as a typed literal but rejects JSON E'"a\\nb"'.
                final int offset = result.length();
                if (national()) {
                    result.append(sql.charAt(prefixStart));
                }
                final int quote = result.length();
                appendTo(result, sql, firstQuote, context, false);
                if (!hasBackslashBeforeQuote(result, quote, result.length() - 1)) {
                    return;
                }
                result.setLength(offset);
            }
            if (!national()) {
                appendTo(result, sql, firstQuote, context, unicodeEscape == 0);
                return;
            }
            // PostgreSQL reads N'...' as NCHAR '...', a bpchar value that ignores trailing spaces in
            // comparisons, while an E string is text. A cast to CHAR of the exact length in characters keeps
            // both the value and those semantics. DuckDB reads either type as VARCHAR.
            result.append("CAST(");
            final int quote = result.length() + 1;
            appendTo(result, sql, firstQuote, context, true);
            int length = 0;
            for (int j = quote + 1, last = result.length() - 1; j < last; j += Character.charCount(result.codePointAt(j))) {
                final char c = result.charAt(j);
                if (c == '\\' || c == '\'') {
                    j++; // a doubled backslash or apostrophe
                }
                length++;
            }
            result.append(" AS CHAR(").append(length).append("))");
        }

        // Whether this is a PostgreSQL N'...' string, which an E prefix cannot keep.
        private boolean national() {
            return style.escapes == StringEscapes.E_PREFIX && unicodeEscape == 0 && !escaped && prefixStart < firstQuote;
        }

        private void appendTo(final StringBuilder result, final String sql, int start, final LiteralContext context, final boolean useEscapeString) {
            if (useEscapeString && sql.charAt(prefixStart) != '_') {
                // HSQLDB uses U& where H2 and PostgreSQL accept E. Match the projection naming policy so
                // the builder won't add the entire literal as an alias when it changes the prefix's case.
                result.append(style != SqlCommentStyle.HSQLDB ? "E" : context == LiteralContext.UPPER_COLUMN ? "U&" : "u&");
            }
            result.append('\'');
            int closing = firstClosing;
            boolean unpaired = false;
            while (true) {
                for (int j = start + 1; j < closing; j++) {
                    final char c = sql.charAt(j);
                    if (c != '\\' || (!useEscapeString && unicodeEscape == 0)) {
                        result.append(c);
                        unpaired = false;
                    } else if (unicodeEscape != 0) {
                        // With a custom UESCAPE a backslash is literal. Encode just that
                        // character so existing Unicode escapes still decode exactly once.
                        result.append(unicodeEscape);
                        if (unicodeEscape != '\\') {
                            result.append("005C");
                        }
                    } else {
                        // E strings already decode pairs, including one split across segments.
                        if (!unpaired) {
                            result.append("\\\\");
                        }
                        unpaired = escaped && !unpaired;
                    }
                }
                if (closing == lastClosing) {
                    break;
                }
                start = nextToken(sql, closing + 1, context.isIdentifierOrProjection(), style, lastCr);
                closing = closingQuote(sql, start, style);
            }
            result.append('\'');
            if (unicodeEscape != 0 && unicodeEscape != '\\') {
                result.append(context == LiteralContext.COLUMN ? " uescape '" : " UESCAPE '").append(unicodeEscape).append('\'');
            }
        }
    }

    // SQLite accepts quoted table names in a FROM list, including parenthesized joins.
    // Keep their commas separate from function arguments and from nested SELECT lists.
    static final class Sqlite {
        private BitSet from;
        private boolean distinct;
        private boolean table;

        Sqlite(final boolean table) {
            this.table = table;
            if (table) {
                beginFrom(0);
            }
        }

        private void beginFrom(final int depth) {
            if (from == null) {
                from = new BitSet();
            }
            from.set(depth);
        }

        void token(final char ch, final String word, final int depth) {
            if (ch == ')' && from != null) {
                from.clear(depth + 1);
            }
            // IS [NOT] DISTINCT FROM introduces a value, even when comments separate the words.
            if (("FROM".equalsIgnoreCase(word) && !distinct) || (ch == '(' && table)) {
                beginFrom(depth);
                table = true;
            } else {
                if (word != null && from != null && from.get(depth) && switch (word.toUpperCase(Locale.ROOT)) {
                    case "SELECT", "WHERE", "GROUP", "HAVING", "WINDOW", "ORDER", "LIMIT", "UNION", "INTERSECT", "EXCEPT" -> true;
                    default -> false;
                }) {
                    from.clear(depth);
                }
                table = (ch == ',' && from != null && from.get(depth)) || "JOIN".equalsIgnoreCase(word);
            }
            distinct = "DISTINCT".equalsIgnoreCase(word);
        }

        boolean needsRewrite(final String sql, final int start, final int closing, final String patternOperator) {
            return hasBackslashBeforeQuote(sql, start, closing) && (patternOperator == null || !sqliteTrailingPattern(sql, patternOperator, start, closing));
        }

        void appendTo(final StringBuilder result, final String sql, final int start, final int closing, final int previousStart, final int previousEnd) {
            if (!table && !sqliteIdentifierPosition(sql, previousStart, previousEnd, closing)) {
                appendSqliteString(result, sql, start, closing);
                return;
            }
            // Keep single-quoted aliases distinct from string values, including in a subquery.
            // A leading marker in brackets can be parsed as a subscript parameter.
            final String name = sql.substring(start + 1, closing).replace("''", "'");
            // ParsedSql skips leading whitespace inside brackets before checking for ':' or '?'.
            final String stripped = name.stripLeading();
            if (name.indexOf(']') < 0 && !stripped.startsWith(":") && !stripped.startsWith("?")) {
                // Keep a token boundary before '[' so an adjacent alias cannot become a glued array subscript.
                separatePrefix(result, sql, start);
                result.append('[').append(name).append(']');
            } else {
                result.append(sql, start, closing + 1);
            }
        }
    }

    // SQLite can use a range scan for a literal pattern and ESCAPE character but not for
    // a function result. A simple ORDER BY or LIMIT after it needs no parameter parsing.
    private static boolean sqliteTrailingPattern(final String sql, final String operator, final int start, final int closing) {
        if (!"LIKE".equalsIgnoreCase(operator) && !"GLOB".equalsIgnoreCase(operator) && !"ESCAPE".equalsIgnoreCase(operator)) {
            return false;
        }
        // Stop at the next quote, comment or bind marker. Lookaheads for successive
        // patterns cannot overlap, so the total work stays linear.
        for (int i = closing + 1; i < sql.length(); i++) {
            final char c = sql.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isLetterOrDigit(c) && "_.,=<>".indexOf(c) < 0) {
                return false;
            }
        }
        // After a doubled apostrophe the generic parser can interpret the rest as SQL.
        final int quote = sql.indexOf('\'', start + 1, closing);
        for (int i = quote; i >= 0 && i < closing; i++) {
            final char c = sql.charAt(i);
            if (Character.isWhitespace(c) || ":?#/-;".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean sqliteIdentifierPosition(final String sql, final int start, final int end, final int closing) {
        int following = closing + 1;
        while (following < sql.length() && Character.isWhitespace(sql.charAt(following))) {
            following++;
        }
        if (following < sql.length() && sql.charAt(following) == '.') {
            return true; // a qualifier in 'table'.column
        }
        if (start < 0) {
            return false;
        }
        final char ch = sql.charAt(start);
        if (!Character.isJavaIdentifierStart(ch)) {
            // ':', '@' and '#' start a bind parameter, which takes an alias as '?' does.
            return Character.isDigit(ch) || ")]'\"`[?:@#.".indexOf(ch) >= 0;
        }

        // An expression can be followed by a quoted alias without AS. SQL operators and
        // clauses expecting an operand still introduce ordinary string values.
        return switch (sql.substring(start, end).toUpperCase(Locale.ROOT)) {
            case "SELECT", "DISTINCT", "FROM", "ALL", "WHERE", "ON", "HAVING", "BY", "LIMIT", "OFFSET", "AND", "OR", "NOT", "IS", "IN", "LIKE", "GLOB", "REGEXP", "MATCH", "ESCAPE", "BETWEEN", "CASE", "WHEN", "THEN", "ELSE", "RETURNING" -> false;
            default -> true;
        };
    }

    private static void appendSqliteString(final StringBuilder result, final String sql, final int start, final int closing) {
        // A single REPLACE avoids one concatenation per backslash, which can exceed
        // SQLite's expression depth limit. Double existing pairs as well as single slashes.
        separatePrefix(result, sql, start);
        result.append("REPLACE('");
        for (int i = start + 1; i < closing; i++) {
            final char c = sql.charAt(i);
            if (c == '\\') {
                result.append(c);
            }
            result.append(c);
        }
        result.append("', '\\\\', CHAR(92))");
    }

    // The opening quote in THEN'text' was a token boundary. Keep it when inserting
    // an E or U& prefix or a function call, so THEN and REPLACE cannot become one name.
    private static void separatePrefix(final StringBuilder result, final String sql, final int start) {
        if (start > 0 && Character.isJavaIdentifierPart(sql.codePointBefore(start))) {
            result.append(' ');
        }
    }

    // A keyword can touch the quote without being a prefix, as in THEN'text'. Leave
    // other prefixes (binary, character set introducers, escape strings) to their own grammar.
    private static boolean followsKeyword(final String sql, final int quote) {
        int start = quote;
        while (start > 0 && Character.isJavaIdentifierPart(sql.codePointBefore(start))) {
            start -= Character.charCount(sql.codePointBefore(start));
        }
        return switch (sql.substring(start, quote).toUpperCase(Locale.ROOT)) {
            // Pattern operators such as ILIKE, REGEXP and SIMILAR TO take an operand as well. A
            // missing one leaves the literal intact, and the named parser can then hide later bindings.
            case "SELECT", "ALL", "DISTINCT", "FROM", "WHERE", "ON", "HAVING", "BY", "AND", "OR", "NOT", "IS", "LIKE", "ILIKE", "REGEXP", "TO", "ESCAPE", "BETWEEN", "CASE", "WHEN", "THEN", "ELSE", "BOTH", "LEADING", "TRAILING", "FOR", "RETURNING" -> true;
            default -> false;
        };
    }

    // A plain string ending in a backslash can make the named parser interpret a following
    // dollar or q literal as SQL. Leave explicit escape strings and U& syntax to their own rules.
    static int standardStringStart(final String sql, final int start, final int closing) {
        if (!hasBackslashBeforeQuote(sql, start, closing) || (start >= 2 && sql.regionMatches(true, start - 2, "U&", 0, 2))) {
            return -1;
        }
        return plainStringStart(sql, start);
    }

    // Returns where a plain or national string starts, or -1 for another prefix.
    private static int plainStringStart(final String sql, final int start) {
        if (start == 0 || !Character.isJavaIdentifierPart(sql.codePointBefore(start)) || followsKeyword(sql, start)) {
            return start;
        }
        return (sql.charAt(start - 1) == 'N' || sql.charAt(start - 1) == 'n') && (start == 1 || !Character.isJavaIdentifierPart(sql.codePointBefore(start - 1)))
                ? start - 1
                : -1;
    }

    /**
     * Returns whether a string literal starts after {@code end}, past whitespace and comments. Two literals
     * separated only by these are either one continued string or a syntax error. A dollar or q literal that
     * is rendered as an ordinary string next to another one could be joined to it by H2 or PostgreSQL, so
     * the caller leaves such a literal for the database to reject.
     */
    static boolean precedesString(final String sql, final int end, final SqlCommentStyle style, final int lastCr) {
        int quote = nextToken(sql, end, false, style, lastCr);
        if (quote + 1 < sql.length() && "nNeEbBxXqQ".indexOf(sql.charAt(quote)) >= 0) {
            quote += (sql.charAt(quote) == 'n' || sql.charAt(quote) == 'N') && (sql.charAt(quote + 1) == 'q' || sql.charAt(quote + 1) == 'Q') ? 2 : 1;
        } else if (sql.regionMatches(true, quote, "U&", 0, 2)) {
            quote += 2;
        }
        return quote < sql.length() && sql.charAt(quote) == '\'';
    }

    /**
     * Appends a dollar-quoted, Oracle q/nq or plain (optionally national) literal as an ordinary quoted string the
     * builder and named parser read correctly: apostrophes doubled, and backslashes escaped with the dialect's
     * mechanism ({@code E'...'}, Snowflake backslash escapes, or an Oracle {@code REPLACE} that is cast back to
     * {@code CHAR}/{@code NCHAR} when the length is unambiguous) when the literal contains a backslash the named parser
     * could misread.
     *
     * @param result the output
     * @param sql the SQL text
     * @param start the index of the literal's first character, including any prefix
     * @param end the exclusive end of the literal
     * @param style the comment style of the dialect
     * @throws IllegalArgumentException if an Oracle q literal uses a whitespace delimiter
     */
    static void appendQuotedLiteral(final StringBuilder result, final String sql, final int start, final int end, final SqlCommentStyle style) {
        final boolean dollar = sql.charAt(start) == '$';
        final boolean national = sql.charAt(start) == 'n' || sql.charAt(start) == 'N';
        final boolean standard = sql.charAt(national ? start + 1 : start) == '\'';
        final int body;
        final int limit;
        if (standard) {
            separatePrefix(result, sql, start);
            body = start + (national ? 2 : 1);
            limit = end - 1;
        } else if (dollar) {
            // The scanner already matched both delimiters, including the case of a PostgreSQL tag.
            final int width = sql.indexOf('$', start + 1) + 1 - start;
            body = start + width;
            limit = end - width;
        } else {
            final int delimiter = start + (national ? 3 : 2);
            final int opening = sql.codePointAt(delimiter);
            if (Character.isWhitespace(opening)) {
                throw new IllegalArgumentException("Invalid Oracle string delimiter");
            }
            // Both a symmetric delimiter and a matched pair have the same UTF-16 width.
            final int width = Character.charCount(opening);
            body = delimiter + width;
            limit = end - width - 1;
        }
        // A backslash next to an apostrophe makes the named parser lose the closing
        // quote. Explicit escape strings decode each doubled backslash once. Snowflake
        // already does so in ordinary quoted literals.
        // H2 treats backslashes literally. Keep a plain string whenever the parser can
        // read it, since an E prefix would invalidate a typed JSON literal.
        final boolean escape = standard
                || (dollar && style != SqlCommentStyle.H2 ? sql.indexOf('\\', body, limit) >= 0 : hasBackslashBeforeQuote(sql, body - 1, limit));
        final boolean oracle = style == SqlCommentStyle.ORACLE;
        // Oracle compares two text literals, or a text literal and a CHAR column, with blank-padded
        // semantics, but REPLACE returns VARCHAR2. Without a cast, CHAR(5) 'ab   ' would stop matching 'ab'.
        final int charLength = oracle && escape ? oracleCharLength(sql, body, limit, standard, national) : -1;
        if (oracle && escape) {
            // Oracle has no E prefix. Decode doubled slashes after parsing, retaining the
            // national character set of an NQ string and all marker-like text in its body.
            result.append(charLength > 0 ? "CAST(REPLACE(" : "REPLACE(");
        }
        result.append(escape && !oracle && style != SqlCommentStyle.SNOWFLAKE ? "E'" : national ? "N'" : "'");
        for (int j = body; j < limit; j++) {
            final char c = sql.charAt(j);
            // The original standard literal already contains doubled apostrophes.
            if (!standard && c == '\'' || escape && c == '\\') {
                result.append(c);
            }
            result.append(c);
        }
        result.append('\'');
        if (oracle && escape) {
            result.append(national ? ", N'\\\\', SUBSTR(N'\\\\', 1, 1))" : ", '\\\\', SUBSTR('\\\\', 1, 1))");
            if (charLength > 0) {
                result.append(national ? " AS NCHAR(" : " AS CHAR(").append(charLength).append("))");
            }
        }
    }

    // Returns the length of an Oracle text literal for a cast to CHAR(n) or NCHAR(n), or -1 if
    // the length could differ: CHAR lengths count bytes by default and NCHAR lengths count UTF-16
    // units. A longer cast would pad the value and a shorter one fails, as does a value beyond the
    // 2000-byte limit of both types (up to 3 bytes per NCHAR character in a UTF8 national
    // character set). Such literals keep the VARCHAR2 result of REPLACE.
    private static int oracleCharLength(final String sql, final int body, final int limit, final boolean standard, final boolean national) {
        int length = 0;
        for (int j = body; j < limit; j++) {
            final char c = sql.charAt(j);
            if (national ? Character.isSurrogate(c) : c >= 128) {
                return -1;
            }
            if (standard && c == '\'') {
                j++; // a doubled apostrophe
            }
            length++;
        }
        return length <= (national ? 666 : 2000) ? length : -1;
    }
}
