package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class JdbcCodeGenerationIdentifierCaseTest extends TestBase {
    @ParameterizedTest
    @ValueSource(strings = { "", ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE" })
    void caseInsensitiveTableLookupsUseTheStoredSpelling(final String settings) throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:;CASE_INSENSITIVE_IDENTIFIERS=TRUE" + settings);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE \"LineItem\" (\"StorageKey\" INT PRIMARY KEY)");
            for (final String table : List.of("lineitem", conn.getSchema() + ".LINEITEM", conn.getCatalog() + "." + conn.getSchema() + ".lineitem")) {
                final String source = JdbcCodeGenerationUtil.generateEntityClass(conn, table);
                assertTrue(source.contains("@Id\n    @Column(name = \"StorageKey\")"), source);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE", ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE" })
    void catalogSpellingFollowsH2ResolutionIndependentlyOfTableCase(final String settings) throws SQLException {
        final String catalog = "TenantDb" + System.nanoTime();
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:" + catalog + settings);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE ledger (id INT PRIMARY KEY)");
            final String table = "\"" + catalog.toUpperCase(java.util.Locale.ROOT) + "\"." + conn.getSchema() + ".ledger";
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, table, "SELECT * FROM " + table);
            assertTrue(source.contains("@Id\n"), source);
        }
    }

    @Test
    void explicitlyDifferentCatalogDoesNotSelectTheCurrentKeyWhenH2FoldsToUpperCase() throws SQLException {
        final String catalog = "TenantDb" + System.nanoTime();
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:" + catalog + ";CASE_INSENSITIVE_IDENTIFIERS=TRUE");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE ledger (id INT PRIMARY KEY)");
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"" + catalog + "\".public.ledger", "SELECT * FROM ledger");
            assertFalse(source.contains("@Id\n"), source);
        }
    }

    @Test
    void caseInsensitiveTablesStillRespectDistinctQuotedSchemasAndLetters() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:;CASE_INSENSITIVE_IDENTIFIERS=TRUE");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA \"Billing\"");
            stmt.execute("CREATE SCHEMA \"BILLING\"");
            stmt.execute("CREATE TABLE \"Billing\".\"LineItem\" (id INT PRIMARY KEY)");
            stmt.execute("CREATE TABLE \"BILLING\".\"LineItem\" (id INT PRIMARY KEY)");
            stmt.execute("CREATE TABLE \"Billing\".\"L\u0130neItem\" (id INT PRIMARY KEY)");
            final String sql = "SELECT s.id AS other_schema, t.id AS other_table, p.id AS own_key FROM \"BILLING\".lineitem s "
                    + "CROSS JOIN \"Billing\".\"L\u0130neItem\" t CROSS JOIN \"Billing\".lineitem p";
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"Billing\".\"lineitem\"", sql);
            assertTrue(source.contains("@Id\n    @Column(name = \"OWN_KEY\")"), source);
            assertFalse(source.contains("@Id\n    @Column(name = \"OTHER_"), source);
        }
    }

    @Test
    void unquotedUnicodeNamesFollowIdentifierFoldingWhileQuotedNamesRemainDistinct() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE STRASSE (id INT PRIMARY KEY)");
            stmt.execute("CREATE TABLE \"stra\u00dfe\" (id INT PRIMARY KEY)");
            final String sql = "SELECT q.id AS quoted_key, p.id AS plain_key FROM \"stra\u00dfe\" q CROSS JOIN stra\u00dfe p";
            final String plain = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "stra\u00dfe", sql);
            assertTrue(plain.contains("@Id\n    @Column(name = \"PLAIN_KEY\")"), plain);
            assertFalse(plain.contains("@Id\n    @Column(name = \"QUOTED_KEY\")"), plain);
            final String quoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"stra\u00dfe\"", sql);
            assertTrue(quoted.contains("@Id\n    @Column(name = \"QUOTED_KEY\")"), quoted);
            assertFalse(quoted.contains("@Id\n    @Column(name = \"PLAIN_KEY\")"), quoted);
        }
    }
}
