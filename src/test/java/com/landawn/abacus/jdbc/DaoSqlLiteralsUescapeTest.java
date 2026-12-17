package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.DaoSqlLiterals.LiteralContext;
import com.landawn.abacus.jdbc.DaoSqlLiterals.StringChain;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;

/** HSQLDB rewrites a string that needs backslash escaping as a U& literal, which a following UESCAPE clause would then modify. */
class DaoSqlLiteralsUescapeTest extends TestBase {

    private static String hsqldb(final String sql, final boolean column) {
        final SqlCommentStyle style = SqlCommentStyle.HSQLDB;
        final StringChain chain = DaoSqlLiterals.stringChain(sql, sql.indexOf('\''), column, style, style.lastHsqlCarriageReturn(sql));
        if (chain == null) {
            return null;
        }
        final StringBuilder result = new StringBuilder(sql.substring(0, chain.prefixStart()));
        chain.appendTo(result, sql, column ? LiteralContext.COLUMN : LiteralContext.PREDICATE);
        return result.append(sql, chain.end() + 1, sql.length()).toString();
    }

    @Test
    void plainStringBeforeUescapeIsLeftForTheDatabaseToReject() {
        // Previously rewritten to u&'a\\' UESCAPE '!', a valid literal with the value a\\ instead of a syntax error.
        assertNull(hsqldb("x = 'a\\' UESCAPE '!' AND y = :y", false));
        assertNull(hsqldb("x = N'a\\' 'b' UESCAPE '!'", false));
        assertNull(hsqldb("'a\\' uescape '+' v1", true));
        assertNull(hsqldb("x = 'a\\' /* c */ UESCAPE /* d */ '!'", false));
    }

    @Test
    void otherStringsAreStillRewritten() {
        assertEquals("x = u&'a\\\\' AND y = :y", hsqldb("x = 'a\\' AND y = :y", false));
        // Without an escape character UESCAPE is an ordinary alias.
        assertEquals("u&'a\\\\' AS UESCAPE", hsqldb("'a\\' UESCAPE", true));
        // A Unicode string keeps its own clause.
        assertEquals("x = U&'a!005C' UESCAPE '!'", hsqldb("x = U&'a\\' UESCAPE '!'", false));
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
}
