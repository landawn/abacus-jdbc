package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.DaoSqlLiterals.StringChain;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;

@Tag("base-test")
class DaoSqlLiteralBoundaryTest {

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

    @ParameterizedTest
    @ValueSource(strings = { "q' invalid '", "nq'\tinvalid\t'" })
    void whitespaceCannotDelimitAnOracleAlternativeString(final String sql) {
        final StringBuilder result = new StringBuilder("SELECT ");
        assertThrows(IllegalArgumentException.class, () -> DaoSqlLiterals.appendQuotedLiteral(result, sql, 0, sql.length(), SqlCommentStyle.ORACLE));
        assertEquals("SELECT ", result.toString());
    }
}
