/*
 * Copyright (c) 2021, Haiyang Li.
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

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

/**
 * Shared rendering rules for SQL table/column identifiers used by the SQL-generating utilities in
 * this package ({@link DataTransferUtil} and {@link JdbcCodeGenerationUtil}); {@link JdbcUtil} also
 * uses its delimiter-decoding, validation and quoting helpers when it splits, looks up and renders qualified
 * identifiers (for example in {@code tableExists}, {@code dropTableIfExists} and {@link DBLock} table names).
 *
 * <p>Identifier quoting in generated SQL is disabled by the fixed {@link #IDENTIFIER_QUOTING_ENABLED} policy.
 * Only simple undelimited names are rendered. Explicit delimiters, punctuation, common reserved names and bare
 * expressions such as {@code ROWNUM} and {@code CURRENT_PATH} are rejected; exact metadata names must also retain
 * their identity under the database's case-folding rules.
 * Database-specific identifier restrictions still apply. Caller-provided SQL and expressions are not rewritten.</p>
 *
 * <p>The pure dialect lookup {@link #quoteString(ProductInfo)}, parsing and {@link #quoteIdentifier(String, String)}
 * encoding helpers remain available independently of that policy. The connection-based delimiter lookup returns
 * {@code null} without accessing metadata while quoting is disabled. Callers must still guard work preparing its
 * arguments; validation, metadata name decoding and parsing caller-provided SQL still run while quoting is disabled.
 * If quoting is enabled in a future build, non-simple or explicitly delimited caller names and exact metadata names
 * use the database's delimiter.</p>
 */
final class SqlIdentifierUtil {

    /** Fixed build policy: changing this requires recompilation; an operation cannot observe a mid-statement toggle. */
    private static final boolean IDENTIFIER_QUOTING_ENABLED = false;

    /** Length bounds of {@link #UNQUOTED_KEYWORDS}, a fast pre-check; derived from the set so a new keyword is never skipped. */
    private static final int MIN_UNQUOTED_KEYWORD_LENGTH;
    private static final int MAX_UNQUOTED_KEYWORD_LENGTH;

    /**
     * Common SQL keywords and bare value expressions that must not be emitted as unquoted identifiers.
     * USER/CURRENT_USER, CURRENT_PATH and ROWNUM can execute successfully while reading an expression instead of
     * the stored column. H2 also evaluates UNKNOWN as SQL NULL and _ROWID_ as its internal row identifier, even if
     * the table has columns with those exact names. An expression in a key predicate can update the wrong row.
     * This is deliberately not an exhaustive list of every database's reserved words.
     */
    private static final Set<String> UNQUOTED_KEYWORDS;

    static {
        final TreeSet<String> keywords = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Collections.addAll(keywords, "ALL", "ALTER", "AND", "ANY", "AS", "ASC", "BETWEEN", "BY", "CASE", "CHECK", "COLUMN", "CONSTRAINT", "CREATE", "CROSS",
                "CURRENT_CATALOG", "CURRENT_DATE", "CURRENT_PATH", "CURRENT_ROLE", "CURRENT_SCHEMA", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER",
                "DEFAULT", "DELETE", "DESC", "DISTINCT", "DROP", "ELSE", "END", "EXCEPT", "EXISTS", "FALSE", "FETCH", "FOR", "FOREIGN", "FROM", "FULL", "GRANT",
                "GROUP", "HAVING", "IN", "INNER", "INSERT", "INTERSECT", "INTO", "IS", "JOIN", "LEFT", "LIKE", "LIMIT", "LOCALTIME", "LOCALTIMESTAMP",
                "NATURAL", "NOT", "NULL", "OFFSET", "ON", "OR", "ORDER", "OUTER", "PRIMARY", "REFERENCES", "RETURNING", "RIGHT", "ROWNUM", "SELECT",
                "SESSION_USER", "SET", "SOME", "SYSTEM_USER", "TABLE", "THEN", "TRUE", "UNION", "UNIQUE", "UNKNOWN", "UPDATE", "USER", "USING", "VALUE",
                "VALUES", "WHEN", "WHERE", "WITH", "YEAR", "_ROWID_");
        UNQUOTED_KEYWORDS = Collections.unmodifiableSet(keywords);

        int minLength = Integer.MAX_VALUE;
        int maxLength = 0;

        for (final String keyword : keywords) {
            minLength = Math.min(minLength, keyword.length());
            maxLength = Math.max(maxLength, keyword.length());
        }

        MIN_UNQUOTED_KEYWORD_LENGTH = minLength;
        MAX_UNQUOTED_KEYWORD_LENGTH = maxLength;
    }

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private SqlIdentifierUtil() {
        // utility class - prevent instantiation.
    }

    /**
     * Returns the fixed policy for identifier quoting in generated SQL. Use this accessor for policy checks
     * so compilers do not flag the retained quoting branches as dead code when the policy is disabled.
     *
     * @return {@code true} if this build permits generated SQL to use delimited identifiers
     */
    static boolean isIdentifierQuotingEnabled() {
        return IDENTIFIER_QUOTING_ENABLED;
    }

    /**
     * H2 accepts case variants of its catalog in SQL when DATABASE_TO_UPPER is disabled, even when
     * metadata searches require the stored spelling. This rule does not extend to schema names.
     *
     * @param metadata metadata for the connection resolving the name
     * @param requestedCatalog the decoded, case-normalized catalog from the SQL identifier
     * @param currentCatalog the connection's catalog, or {@code null} if unknown
     * @return the current catalog for an equivalent H2 spelling, otherwise the requested catalog
     * @throws SQLException if the database product or identifier case rules cannot be read
     */
    static String metadataCatalog(final DatabaseMetaData metadata, final String requestedCatalog, final String currentCatalog) throws SQLException {
        if (requestedCatalog != null && !requestedCatalog.equals(currentCatalog) && requestedCatalog.equalsIgnoreCase(currentCatalog)
                && "H2".equalsIgnoreCase(metadata.getDatabaseProductName()) && !metadata.storesUpperCaseIdentifiers()) {
            return currentCatalog;
        }
        return requestedCatalog;
    }

    /**
     * Tests the lexical, common-keyword and bare-expression restrictions for identifiers rendered without delimiters.
     *
     * @param identifier the decoded identifier to test; may be {@code null} or empty
     * @return {@code true} if the identifier has simple lexical form and is not a known keyword or bare expression;
     *         database-specific restrictions and stored letter case are not checked
     */
    static boolean isUnquotedIdentifier(final String identifier) {
        if (!isSimpleSqlIdentifier(identifier)) {
            return false;
        }

        final int len = identifier.length();
        return len < MIN_UNQUOTED_KEYWORD_LENGTH || len > MAX_UNQUOTED_KEYWORD_LENGTH || !UNQUOTED_KEYWORDS.contains(identifier);
    }

    /**
     * Rejects an explicit delimiter rather than silently changing an exact name to a case-folded name.
     *
     * @param identifier the identifier included in the error message
     * @param explicitlyDelimited whether the caller supplied a delimited identifier
     * @throws IllegalArgumentException if {@code explicitlyDelimited} is {@code true} while quoting is disabled
     */
    static void checkExplicitDelimiters(final String identifier, final boolean explicitlyDelimited) {
        if (!isIdentifierQuotingEnabled() && explicitlyDelimited) {
            throw quotingDisabled(identifier);
        }
    }

    private static IllegalArgumentException quotingDisabled(final String identifier) {
        return new IllegalArgumentException("Identifier quoting is disabled; cannot render identifier: " + identifier);
    }

    private static String checkUnquotedIdentifier(final String identifier) {
        if (!isUnquotedIdentifier(identifier)) {
            throw quotingDisabled(identifier);
        }
        return identifier;
    }

    /**
     * Reads how the database stores unquoted identifiers.
     *
     * @param metadata the connection's metadata
     * @return 1 for upper-case storage, -1 for lower-case storage, and 0 for preserved (mixed) or unknown case
     * @throws SQLException if the driver cannot report its identifier case rules
     */
    static int unquotedIdentifierCase(final DatabaseMetaData metadata) throws SQLException {
        return metadata.storesUpperCaseIdentifiers() ? 1 : (metadata.storesLowerCaseIdentifiers() ? -1 : 0);
    }

    /**
     * Tests whether an exact stored name would resolve to a different name if rendered without delimiters, because the
     * database folds unquoted identifiers to the other letter case.
     *
     * @param identifier the exact, decoded identifier; must not be {@code null}
     * @param unquotedIdentifierCase the result of {@link #unquotedIdentifierCase(DatabaseMetaData)}
     * @return {@code true} if the identifier is not already in the folded case (always {@code false} for 0)
     */
    static boolean isMismatchedUnquotedCase(final String identifier, final int unquotedIdentifierCase) {
        return (unquotedIdentifierCase > 0 && !identifier.equals(identifier.toUpperCase(Locale.ROOT)))
                || (unquotedIdentifierCase < 0 && !identifier.equals(identifier.toLowerCase(Locale.ROOT)));
    }

    /**
     * Returns a dialect delimiter when no connection metadata is available. SQL Server/ASE use brackets;
     * MySQL, MariaDB, Spark, Databricks, Hive and BigQuery use backticks. Other products use double quotes.
     *
     * @param dbProductInfo the resolved database product, or {@code null} if it is unknown
     * @return the quote string to wrap delimited identifiers with
     */
    static String quoteString(final ProductInfo dbProductInfo) {
        final String product = dbProductInfo == null ? null : dbProductInfo.name();
        return usesBracketQuotes(product) ? "["
                : Strings.containsAnyIgnoreCase(product, "MySQL", "MariaDB", "Spark", "Databricks", "Hive", "BigQuery") ? "`" : "\"";
    }

    /**
     * Reads the connection's identifier delimiter, returning {@code null} without accessing the connection or
     * inspecting the database product when identifier quoting is disabled. When enabled, SQL Server and ASE use
     * brackets because their reported double quote depends on a session option.
     *
     * @param conn the connection whose metadata supplies the quote string; ignored when quoting is disabled
     * @param dbProductInfo the database product; ignored when quoting is disabled
     * @return the opening delimiter, or {@code null} when quoting is disabled or the driver reports no quoting support
     * @throws UncheckedSQLException if reading identifier metadata fails while quoting is enabled
     */
    static String quoteString(final Connection conn, final ProductInfo dbProductInfo) throws UncheckedSQLException {
        if (!isIdentifierQuotingEnabled()) {
            return null;
        }
        if (usesBracketQuotes(dbProductInfo == null ? null : dbProductInfo.name())) {
            return "[";
        }
        try {
            final String quote = conn.getMetaData().getIdentifierQuoteString();
            return Strings.isBlank(quote) ? null : quote.trim();
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Identifies products with session-independent bracket delimiters.
     *
     * @param product the database product name; may be {@code null}
     * @return {@code true} for a recognized SQL Server or ASE product name, ignoring case
     */
    static boolean usesBracketQuotes(final String product) {
        return Strings.containsAnyIgnoreCase(product, "SQL Server", "Adaptive Server Enterprise", "SAP ASE") || "ASE".equalsIgnoreCase(product);
    }

    /**
     * Wraps an identifier in the given quote string, doubling embedded closing delimiters.
     * An opening bracket uses a closing bracket; other delimiters are symmetric.
     * This encoding primitive always escapes its input, including when SQL rendering disables quoting.
     *
     * @param identifier the decoded (undelimited) identifier text
     * @param quote the quote string to wrap with
     * @return the delimited identifier
     * @throws IllegalArgumentException if {@code identifier} is {@code null}, or {@code quote} is {@code null} or blank.
     */
    static String quoteIdentifier(final String identifier, final String quote) throws IllegalArgumentException {
        N.checkArgNotNull(identifier, cs.identifier);
        // Reject blank quote strings such as JDBC's " " sentinel indicating no quoting support.
        N.checkArgNotBlank(quote, cs.quote);

        // Escape any embedded quote character by doubling it, then wrap, so identifiers containing
        // the active quote char produce valid SQL instead of unbalanced/injectable output.
        final String closingQuote = "[".equals(quote) ? "]" : quote;
        return quote + identifier.replace(closingQuote, closingQuote + closingQuote) + closingQuote;
    }

    /**
     * Renders a stored name with the driver's delimiter when quoting is enabled. Otherwise only simple names
     * that are not common SQL keywords or bare expressions can be emitted. The caller must separately check stored letter case.
     *
     * @param identifier the exact, decoded identifier
     * @param quote the driver's delimiter, or {@code null} (or blank) if quoting is unsupported
     * @return the identifier rendered for SQL
     * @throws IllegalArgumentException if the name is {@code null} or blank, or cannot be rendered under the quoting policy
     *         (while quoting is disabled: not a simple name, or a common keyword or bare expression)
     */
    static String renderStoredIdentifier(final String identifier, final String quote) {
        N.checkArgNotBlank(identifier, cs.identifier);
        if (!isIdentifierQuotingEnabled()) {
            return checkUnquotedIdentifier(identifier);
        }
        if (!Strings.isBlank(quote)) {
            return quoteIdentifier(identifier, quote);
        }
        if (!isUnquotedIdentifier(identifier)) {
            throw new IllegalArgumentException("Database does not support quoting identifier: " + identifier);
        }
        return identifier;
    }

    /**
     * Renders an exact metadata name, rejecting a spelling that would resolve differently without delimiters.
     *
     * @param identifier the exact metadata name
     * @param quote the driver's delimiter, or {@code null} (or blank) if quoting is unsupported
     * @param unquotedIdentifierCase positive for upper-case storage, negative for lower-case storage, zero for no folding
     * @return the SQL identifier
     * @throws IllegalArgumentException if the name is {@code null} or blank, or cannot be rendered under the current quoting
     *         policy or without delimiter support (including a spelling that does not match the folded storage case)
     */
    static String renderStoredIdentifier(final String identifier, final String quote, final int unquotedIdentifierCase) {
        N.checkArgNotBlank(identifier, cs.identifier);
        if (!isIdentifierQuotingEnabled()) {
            if (isMismatchedUnquotedCase(identifier, unquotedIdentifierCase)) {
                throw quotingDisabled(identifier);
            }
            return checkUnquotedIdentifier(identifier);
        }
        if (!Strings.isBlank(quote)) {
            return quoteIdentifier(identifier, quote);
        }
        // WHY: Even when quoting is enabled by policy, a driver with quote == null renders the identifier unquoted,
        // so stored letter case must still match the database's unquoted case-folding rule.
        if (isMismatchedUnquotedCase(identifier, unquotedIdentifierCase) || !isUnquotedIdentifier(identifier)) {
            throw new IllegalArgumentException("Database does not support quoting identifier: " + identifier);
        }
        return identifier;
    }

    /**
     * Tests whether an identifier has simple undelimited SQL lexical form: an ASCII letter or underscore
     * followed by ASCII letters, digits or underscores.
     *
     * @param identifier the identifier to test; may be {@code null} or empty
     * @return {@code true} if the identifier has simple lexical form; keywords and letter case are not checked
     */
    static boolean isSimpleSqlIdentifier(final String identifier) {
        if (Strings.isEmpty(identifier)) {
            return false;
        }

        final char first = identifier.charAt(0);

        if (!(Strings.isAsciiAlpha(first) || first == '_')) {
            return false;
        }

        for (int i = 1, len = identifier.length(); i < len; i++) {
            final char ch = identifier.charAt(i);

            if (!(Strings.isAsciiAlpha(ch) || Strings.isAsciiNumeric(ch) || ch == '_')) {
                return false;
            }
        }

        return true;
    }

    /**
     * Removes the outer text that {@link JdbcUtil#splitQualifiedSqlIdentifier(String, String)} skips before the
     * first part can open a delimiter: the characters {@link String#trim()} removes (including control
     * characters such as U+0001), then Unicode whitespace. Stripping whitespace alone would leave a
     * leading control character that the parser discards, hiding the delimiter the parser decoded.
     *
     * @param identifier the raw, caller-supplied identifier text; may be {@code null}
     * @return the text with that outer prefix and suffix removed, never {@code null}
     */
    private static String stripAsParsed(final String identifier) {
        return identifier == null ? "" : Strings.stripToEmpty(identifier.trim());
    }

    /**
     * Tests whether an identifier is a single identifier wrapped in a matching pair of delimiters (once outer text
     * skipped by the identifier parser is removed, see {@code stripAsParsed}), with any embedded closing delimiters
     * escaped by doubling.
     *
     * @param identifier the raw, caller-supplied identifier text
     * @return {@code true} if the text opens and closes with the same delimiter style and has no unescaped interior closing delimiter
     */
    static boolean isDelimitedIdentifier(final String identifier) {
        final String trimmed = stripAsParsed(identifier);
        final int len = trimmed.length();

        if (len < 2) {
            return false;
        }

        final char first = trimmed.charAt(0);
        final char closingQuote = closingDelimiter(first);

        if (closingQuote == 0 || trimmed.charAt(len - 1) != closingQuote) {
            return false;
        }

        // Verify every interior closing delimiter is doubled so multi-part or malformed text such as
        // "\"a\".\"b\"" or "[a]b]" is not misclassified as one delimited identifier.
        for (int i = 1, end = len - 1; i < end; i++) {
            if (trimmed.charAt(i) == closingQuote) {
                if (i + 1 < end && trimmed.charAt(i + 1) == closingQuote) {
                    i++;
                } else {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Removes a matching pair of identifier delimiters and unescapes doubled delimiters inside the
     * body, so the returned text is the literal identifier. Inputs that are not a single well-formed
     * delimited identifier are returned with only surrounding whitespace stripped.
     *
     * <p>Unescaping matters because callers re-quote the result: without it, {@code "a""b"} would
     * decode to the body {@code a""b} and re-quote to {@code "a""""b"}.</p>
     *
     * <p>Strips the same outer characters as {@link #isDelimitedIdentifier(String)} (including leading/trailing
     * control characters such as U+0001) so callers pairing the two helpers agree on delimited inputs.</p>
     *
     * @param identifier the raw, caller-supplied identifier text
     * @return the decoded identifier if {@code identifier}, stripped of outer blanks/control characters, is one well-formed
     *         delimited identifier; otherwise {@code identifier} stripped of those outer characters (for example {@code "a"."b"}
     *         or {@code [a]b]}); an empty string for {@code null}
     */
    static String stripIdentifierDelimiters(final String identifier) {
        return stripIdentifierDelimiters(identifier, true);
    }

    private static String stripIdentifierDelimiters(final String identifier, final boolean stripControlChars) {
        final String trimmed = stripControlChars ? stripAsParsed(identifier) : Strings.stripToEmpty(identifier);
        final int len = trimmed.length();

        if (len < 2) {
            return trimmed;
        }

        final char first = trimmed.charAt(0);
        final char closingQuote = closingDelimiter(first);
        final int end = len - 1;

        if (closingQuote == 0 || trimmed.charAt(end) != closingQuote) {
            return trimmed;
        }

        boolean hasEscapedQuote = false;

        for (int i = 1; i < end; i++) {
            if (trimmed.charAt(i) == closingQuote) {
                if (i + 1 < end && trimmed.charAt(i + 1) == closingQuote) {
                    hasEscapedQuote = true;
                    i++;
                } else {
                    return trimmed;
                }
            }
        }

        if (!hasEscapedQuote) {
            return trimmed.substring(1, end);
        }

        final StringBuilder sb = new StringBuilder(end - 2);

        for (int i = 1; i < end; i++) {
            final char ch = trimmed.charAt(i);
            sb.append(ch);

            if (ch == closingQuote) {
                i++;
            }
        }

        return sb.toString();
    }

    /**
     * A parsed name owns both arrays. Initially only explicitly delimited parts require exact matches.
     * After folding, canonical names also require exact matches, since trying a different spelling
     * could resolve a different, explicitly quoted table or schema.
     */
    record QualifiedName(String[] parts, boolean[] exact) {
        /**
         * Folds the undelimited parts to the database's storage case and marks every part exact.
         *
         * @param metadata the connection's metadata; not read when every part is already exact
         * @return {@code true} if the parts were folded; {@code false} if every part was already exact or the storage case
         *         is preserved or unknown (parts and flags are then unchanged)
         * @throws SQLException if the identifier case rules cannot be read
         */
        boolean foldUnquotedParts(final DatabaseMetaData metadata) throws SQLException {
            // Fully delimited names work even with a driver that cannot report unquoted case rules.
            return N.contains(exact, false) && foldUnquotedParts(unquotedIdentifierCase(metadata));
        }

        /**
         * Folds any undelimited parts to {@code storageCase} and marks every part exact.
         *
         * <p>Unlike {@link #foldUnquotedParts(DatabaseMetaData)}, this overload returns {@code storageCase != 0}
         * even when every part was already exact, because callers that compare two parsed names (such as
         * {@code DaoImpl}) use the return value to record whether the driver applies case folding.</p>
         *
         * @param storageCase positive for upper-case storage, negative for lower-case storage, zero for preserved/unknown case
         * @return {@code true} if {@code storageCase != 0}, otherwise {@code false} (leaving parts and flags unchanged)
         */
        boolean foldUnquotedParts(final int storageCase) {
            if (storageCase == 0) {
                return false;
            }

            for (int i = 0; i < parts.length; i++) {
                if (!exact[i]) {
                    parts[i] = storageCase > 0 ? parts[i].toUpperCase(Locale.ROOT) : parts[i].toLowerCase(Locale.ROOT);
                    exact[i] = true;
                }
            }

            return true;
        }
    }

    /**
     * Splits a one-, two- or three-part identifier. Record the delimiter while finding each part's end,
     * before decoding removes it. A quoted dot or doubled closing delimiter stays inside its component.
     * As with {@link JdbcUtil#splitQualifiedSqlIdentifier(String, String)}, callers generating SQL must
     * also validate the resulting names against the rendering policy.
     *
     * @param qualifiedName the raw name, such as {@code table}, {@code schema.table} or {@code catalog.schema.table}
     * @param argName the argument name used in exception messages
     * @return the decoded parts in order, each flagged {@code exact} if it was explicitly delimited
     * @throws IllegalArgumentException if {@code qualifiedName} is {@code null} or blank, has more than three parts, has an
     *         empty part, has text after a part's closing delimiter, or has an unterminated delimiter
     */
    static QualifiedName parseQualifiedName(final String qualifiedName, final String argName) throws IllegalArgumentException {
        N.checkArgNotBlank(qualifiedName, argName);

        final String trimmed = qualifiedName.trim();
        String first = null;
        String second = null;
        boolean firstDelimited = false;
        boolean secondDelimited = false;
        int start = 0;
        char closingQuote = 0;
        boolean quotedPartClosed = false;
        // Remember whether the component has started instead of rescanning its leading whitespace for every character.
        boolean atPartStart = true;

        for (int i = 0, len = trimmed.length(); i < len; i++) {
            final char ch = trimmed.charAt(i);
            if (closingQuote != 0) {
                if (ch == closingQuote) {
                    if (i + 1 < len && trimmed.charAt(i + 1) == closingQuote) {
                        i++;
                    } else {
                        closingQuote = 0;
                        quotedPartClosed = true;
                    }
                }
            } else if (ch == '.') {
                if (second != null) {
                    throw new IllegalArgumentException("Invalid " + argName + ": " + qualifiedName);
                }

                final String part = decodeIdentifierPart(trimmed.substring(start, i), qualifiedName, argName);
                if (first == null) {
                    first = part;
                    firstDelimited = quotedPartClosed;
                } else {
                    second = part;
                    secondDelimited = quotedPartClosed;
                }

                start = i + 1;
                atPartStart = true;
                quotedPartClosed = false;
            } else if (!Character.isWhitespace(ch)) {
                if (quotedPartClosed) {
                    throw new IllegalArgumentException("Invalid " + argName + ": " + qualifiedName);
                }

                if (atPartStart) {
                    closingQuote = closingDelimiter(ch);
                    atPartStart = false;
                }
            }
        }

        if (closingQuote != 0) {
            throw new IllegalArgumentException("Invalid " + argName + ": " + qualifiedName);
        }

        final String last = decodeIdentifierPart(trimmed.substring(start), qualifiedName, argName);
        if (first == null) {
            return new QualifiedName(new String[] { last }, new boolean[] { quotedPartClosed });
        }

        return second == null ? new QualifiedName(new String[] { first, last }, new boolean[] { firstDelimited, quotedPartClosed })
                : new QualifiedName(new String[] { first, second, last }, new boolean[] { firstDelimited, secondDelimited, quotedPartClosed });
    }

    private static String decodeIdentifierPart(final String text, final String qualifiedName, final String argName) {
        // Inner components of a qualified name (e.g. a.\u0001[b]) keep control characters so they remain non-delimited.
        final String part = stripIdentifierDelimiters(text, false);
        if (Strings.isEmpty(part)) {
            throw new IllegalArgumentException("Invalid " + argName + ": " + qualifiedName);
        }

        return part;
    }

    /**
     * Returns which parts of a table name are explicitly delimited, truncated or padded with {@code false} to the
     * requested number of parts (leading parts first).
     *
     * @param qualifiedName the raw table name; {@code null} or blank yields all {@code false}
     * @param partCount the length of the returned array
     * @return the delimiter flags
     * @throws IllegalArgumentException if {@code partCount} is positive and a non-blank {@code qualifiedName} is malformed
     *         (see {@link #parseQualifiedName(String, String)})
     * @throws NegativeArraySizeException if {@code partCount} is negative
     */
    static boolean[] explicitlyDelimitedIdentifierParts(final String qualifiedName, final int partCount) throws NegativeArraySizeException {
        if (partCount <= 0 || Strings.isBlank(qualifiedName)) {
            return new boolean[partCount];
        }

        final boolean[] flags = parseQualifiedName(qualifiedName, cs.tableName).exact();
        return flags.length == partCount ? flags : java.util.Arrays.copyOf(flags, partCount);
    }

    /**
     * Renders a (possibly qualified) table name for the given database product.
     *
     * @param tableName the raw, caller-supplied table name; may be qualified and may use delimiters
     * @param dbProductInfo the resolved database product, or {@code null} if it is unknown
     * @return the rendered table name
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, blank, malformed, or cannot be rendered
     *         under the fixed quoting policy
     */
    static String renderTableName(final String tableName, final ProductInfo dbProductInfo) throws IllegalArgumentException {
        return renderTableNameWithQuote(tableName, isIdentifierQuotingEnabled() ? quoteString(dbProductInfo) : null);
    }

    /**
     * Renders a caller-supplied table name under the fixed policy, using the connection's delimiter only when enabled.
     *
     * @param tableName the raw table name, optionally qualified by schema and catalog
     * @param quote the opening identifier delimiter, or {@code null} if quoting is unsupported; ignored while quoting is disabled
     * @return the table name with each component rendered under the current quoting policy
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, blank, malformed, or cannot be rendered
     *         under the fixed quoting policy
     */
    static String renderTableNameWithQuote(final String tableName, final String quote) throws IllegalArgumentException {
        // A simple non-keyword needs neither qualification parsing nor a delimiter array in either quoting mode.
        if (isUnquotedIdentifier(tableName)) {
            return tableName;
        }

        final QualifiedName name = parseQualifiedName(tableName, cs.tableName);
        final String[] parts = name.parts();
        final boolean[] explicitlyDelimitedParts = name.exact();

        if (!isIdentifierQuotingEnabled()) {
            for (int i = 0; i < parts.length; i++) {
                checkExplicitDelimiters(parts[i], explicitlyDelimitedParts[i]);
                checkUnquotedIdentifier(parts[i]);
            }
            return String.join(".", parts);
        }

        // CAVEAT (quoting-enabled branch, dead while IDENTIFIER_QUOTING_ENABLED is false; also in renderColumnNameWithQuote and
        // checkColumnName): an undelimited simple name that is a common keyword or bare expression (e.g. year) is delimited with
        // the spelling given. On a database folding unquoted names to upper case (Oracle, H2, Db2) a column created as an
        // unquoted year is stored as YEAR, so "year" would miss it. Before enabling quoting, delimit such a name in its stored
        // case (as the metadata-aware renderStoredIdentifier(identifier, quote, unquotedIdentifierCase) callers require),
        // which these methods cannot know: they get no identifier-case metadata.
        if (parts.length == 1) {
            return renderTableOrColumnPart(parts[0], explicitlyDelimitedParts[0], quote);
        }

        final StringBuilder sb = new StringBuilder(tableName.length() + parts.length * 2);

        for (int i = 0, len = parts.length; i < len; i++) {
            if (i > 0) {
                sb.append('.');
            }

            sb.append(renderTableOrColumnPart(parts[i], explicitlyDelimitedParts[i], quote));
        }

        return sb.toString();
    }

    private static String renderTableOrColumnPart(final String part, final boolean explicitlyDelimited, final String quote) {
        if (explicitlyDelimited) {
            // Never drop explicit delimiters when quoting is unsupported; unquoted rendering could case-fold to another object.
            if (Strings.isBlank(quote)) {
                throw new IllegalArgumentException("Database does not support quoting identifier: " + part);
            }
            return renderStoredIdentifier(part, quote);
        }
        return !isUnquotedIdentifier(part) ? renderStoredIdentifier(part, quote) : part;
    }

    /**
     * Renders a single column name for the given database product. Explicit delimiters are rejected while quoting
     * is disabled; when enabled they are decoded and replaced with the active dialect's delimiter.
     *
     * @param columnName the raw, caller-supplied column name
     * @param dbProductInfo the resolved database product, or {@code null} if it is unknown
     * @return the rendered column name
     * @throws IllegalArgumentException if {@code columnName} is {@code null}, blank, not a single identifier, or needs quoting
     */
    static String renderColumnName(final String columnName, final ProductInfo dbProductInfo) throws IllegalArgumentException {
        return renderColumnNameWithQuote(columnName, isIdentifierQuotingEnabled() ? quoteString(dbProductInfo) : null);
    }

    /**
     * Renders a caller-supplied column name under the fixed quoting policy.
     *
     * @param columnName the raw column name, which must contain a single identifier
     * @param quote the opening identifier delimiter, or {@code null} if quoting is unsupported; ignored while quoting is disabled
     * @return the column identifier rendered under the current quoting policy
     * @throws IllegalArgumentException if {@code columnName} is {@code null}, blank, not a single identifier, or cannot be
     *         rendered under the fixed quoting policy
     */
    static String renderColumnNameWithQuote(final String columnName, final String quote) throws IllegalArgumentException {
        if (isUnquotedIdentifier(columnName)) {
            return columnName;
        }

        final QualifiedName name = parseQualifiedName(columnName, cs.columnName);
        final String[] parts = name.parts();

        if (parts.length != 1) {
            throw new IllegalArgumentException("'columnName' must be a single identifier: " + columnName);
        }

        if (!isIdentifierQuotingEnabled()) {
            checkExplicitDelimiters(parts[0], name.exact()[0]);
            return checkUnquotedIdentifier(parts[0]);
        }

        // Parse every input, not just explicitly delimited names: this strips insignificant outer
        // whitespace consistently and prevents an unquoted qualified name from being silently
        // reinterpreted as one literal column containing a dot. See the keyword letter-case caveat in renderTableNameWithQuote.
        return renderTableOrColumnPart(parts[0], name.exact()[0], quote);
    }

    /**
     * Renders an already-decoded column name for the given database product.
     *
     * @param columnName the decoded (undelimited) column name
     * @param dbProductInfo the resolved database product, or {@code null} if it is unknown
     * @param explicitlyDelimited whether the name requires exact spelling; rejected when quoting is disabled,
     *        otherwise re-quoted even if the decoded text is a simple identifier
     * @return the rendered column name
     * @throws IllegalArgumentException if {@code columnName} is {@code null}, blank, or cannot be rendered under the quoting policy
     */
    static String checkColumnName(final String columnName, final ProductInfo dbProductInfo, final boolean explicitlyDelimited) throws IllegalArgumentException {
        N.checkArgNotBlank(columnName, cs.columnName);

        if (!isIdentifierQuotingEnabled()) {
            checkExplicitDelimiters(columnName, explicitlyDelimited);
            return checkUnquotedIdentifier(columnName);
        }

        // See the keyword letter-case caveat in renderTableNameWithQuote.
        return !explicitlyDelimited && isUnquotedIdentifier(columnName) ? columnName : quoteIdentifier(columnName, quoteString(dbProductInfo));
    }

    /**
     * Returns the closing delimiter matching an opening delimiter character, or {@code 0} if not a delimiter.
     *
     * @param opening the character to test
     * @return {@code "}, {@code `}, {@code ]}, or {@code 0}
     */
    private static char closingDelimiter(final char opening) {
        return switch (opening) {
            case '"', '`' -> opening;
            case '[' -> ']';
            default -> 0;
        };
    }
}
