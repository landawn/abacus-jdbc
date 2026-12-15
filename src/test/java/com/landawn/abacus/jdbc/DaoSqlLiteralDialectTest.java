package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;

/**
 * Literal rewrites through the DAO proxy. Statements rendered for PostgreSQL run on H2, which joins adjacent strings
 * and reads E and U&amp; strings, so the tests also check the decoded value.
 */
class DaoSqlLiteralDialectTest extends DaoImplAnnotatedQueryTestSupport {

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

    private static JdbcDataSource h2() {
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
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, "PostgreSQL");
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
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, product);
            assertEquals(List.of(1L), ids(dao, "name = U&'a\\' UESCAPE '!'"));
            assertEquals(List.of(1L), ids(dao, "name = U&'!0061\\' UESCAPE '!'"));
            assertEquals("[xya\\:2]", project(dao, "name || U&'a\\' UESCAPE '!'"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "-", "H2" })
    void h2UnicodeEscapeBeforeABackslashStaysInvalid(final String product) throws SQLException {
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, product.equals("-") ? null : product);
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
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, product.equals("-") ? null : product);
            for (final String predicate : List.of("name = 'x' $$y$$", "name = 'x'$$y$$", "name = $$x$$ $$y$$", "name = $$x$$'y'", "name = $$x$$ /* c */ 'y'")) {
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
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, "PostgreSQL");
            // PostgreSQL rejects a dollar quote as a continuation. Rewritten to 'y', it would have continued 'x'.
            assertThrows(Exception.class, () -> dao.count(Filters.expr("name = 'x'\n$$y$$")));
            assertEquals(1, dao.count(Filters.expr("name = 'x' || $$y$$")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "H2" })
    void patternOperatorsTouchingTheQuoteKeepLaterBindings(final String product) throws SQLException {
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao dao = dao(source, product);
            // ILIKE was not a known keyword, so the literal was not rewritten and the named parser hid the binding.
            // The backslash is the default LIKE escape character. Choose another one so the pattern matches a\.
            assertEquals(List.of(1L), ids(dao, "name ILIKE'A\\' ESCAPE '!'"));
            assertEquals(List.of(1L), ids(dao, "name NOT ILIKE'x%' AND name ILIKE'a\\' ESCAPE '!'"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Snowflake", "H2" })
    void slashLineCommentsCannotSwallowTheRestOfAConfiguredPredicate(final String product) throws SQLException {
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            // H2 also reads // as a line comment, so it can run the SQL rendered for Snowflake.
            final ItemDao dao = dao(source, product);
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
        org.mockito.Mockito.when(database.getDatabaseProductName()).thenReturn("Snowflake");
        final LimitDao dao = create(LimitDao.class);
        assertEquals(0, dao.count(Filters.expr("id > 0 // note\n AND id = 2")));
        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("note"), sql.getValue());
        assertTrue(sql.getValue().replaceAll("\\s+", " ").endsWith("WHERE id > 0 AND id = 2"), sql.getValue());
    }

    @Test
    void detectedDialectIsReusedForLaterLiterals() throws SQLException {
        final JdbcDataSource source = h2();
        try (Connection conn = source.getConnection();
             Statement stmt = schema(conn)) {
            final ItemDao detected = dao(source, null);
            final ItemDao configured = JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build());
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
