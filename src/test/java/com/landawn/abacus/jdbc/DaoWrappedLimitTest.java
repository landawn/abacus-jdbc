package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.stream.Stream;

@Tag("integration")
class DaoWrappedLimitTest extends TestBase {
    @Table("wrapped_limit_row")
    @lombok.Data
    public static class LimitRow {
        @Id
        private Long id;
    }

    @DaoConfig(addLimitForSingleQuery = true)
    interface LimitDao extends ReadOnlyDao<LimitRow, LimitDao> {
    }

    private static Condition wrapped(final String literal, final boolean useCriteria) {
        return useCriteria ? Criteria.builder().where(Filters.expr(literal)).build() : Filters.where(Filters.expr(literal));
    }

    private static List<Long> firstPage(final LimitDao dao, final Condition condition) {
        // Only the first page is requested, so no cursor advancement is necessary.
        try (Stream<Dataset> pages = dao.paginate(condition, 2, (query, previous) -> {
        })) {
            return pages.first().get().getColumn("id");
        }
    }

    private static void createRows(final Statement statement) throws SQLException {
        statement.execute("CREATE TABLE wrapped_limit_row (id BIGINT PRIMARY KEY)");
        statement.executeUpdate("INSERT INTO wrapped_limit_row VALUES (1), (2), (3)");
    }

    private static org.hsqldb.jdbc.JDBCDataSource newHsqlSource(final String name) {
        final var source = new org.hsqldb.jdbc.JDBCDataSource();
        source.setUrl("jdbc:hsqldb:mem:" + name + "_" + UUID.randomUUID() + ";shutdown=true");
        source.setUser("sa");
        source.setPassword("");
        return source;
    }

    @Test
    void sqlServerRejectsOrderingThatCannotBeRenderedWithFetch() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MSSQLServer");
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, ds,
                    SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("Microsoft SQL Server", "16")).build());
            assertEquals(2, firstPage(dao, Filters.expr("id > 0 ORDER BY id")).size());
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> firstPage(dao, Filters.groupBy(Filters.expr("id ORDER BY id"))));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> firstPage(dao, Criteria.builder().groupBy("id").having("COUNT(*) > 0 ORDER BY id").build()));
        }
    }

    @Test
    void promotesAnOrderOnlyWhereWithoutLosingOtherCriteria() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, ds);
            // The clause constructor cannot recognize H2's line comment before dialect resolution.
            final Criteria ordered = Criteria.builder().where(Filters.expr("ORDER // hidden\n BY id DESC")).build();
            assertEquals(List.of(3L, 2L), firstPage(dao, ordered));

            final Criteria grouped = ordered.toBuilder().groupBy("id").having("id < 3").limit(1).build();
            assertEquals(2L, dao.findOnlyOne(grouped).get().getId());
        }
    }

    @Test
    void backslashDoesNotEscapeMySqlIdentifierDelimiter() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_UPPER=FALSE");
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            statement.execute("ALTER TABLE wrapped_limit_row ADD `col\\` INT DEFAULT 1");
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, ds, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("MySQL", "8")).build());
            assertEquals(1, firstPage(dao, Filters.expr("`col\\` = 1 ORDER BY id LIMIT 1")).size());
        }
    }

    @Test
    void hsqldbBackslashesCannotConsumeTheNextLiteralOrBinding() throws SQLException {
        final var source = newHsqlSource("quoted_strings");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build();
            final Condition second = Filters.eq("id", 2L);
            for (final LimitDao dao : List.of(JdbcUtil.createDao(LimitDao.class, source), JdbcUtil.createDao(LimitDao.class, source, dialect))) {
                // The named parser used to treat the following quoted text as SQL, collapsing its whitespace.
                for (final String literal : List.of("'path\\'", "N'\\'", "n'\\' 'a   b'", "'a' 'b\\'", "'\\005C\\'", "'\\\\\\'", "'a\\'' -- :id ?'",
                        "'a\\'' /* note */  :x'", "U&'\\005C' UESCAPE '\\'", "U&'a\\' UESCAPE '!'", "U&'\\' '!0041' UESCAPE '!'", "'a'\u00A0'b\\'",
                        "'a'\u180E'b\\'", "'a'\u0085'b\\'", "CASE WHEN id=2 THEN'abc\\' ELSE 'no' END", "CASE WHEN id=1 THEN 'no' ELSE'abc\\' END",
                        "_UTF16'path\\'", "_UTF8 'path\\'", "_SQL_TEXT 'a' 'b\\'", "_PUBLIC.X'\\'' :id ?'", "LOWER(_UTF8'PATH\\')")) {
                    final String expected;
                    try (var rows = statement.executeQuery("SELECT " + literal + " FROM wrapped_limit_row WHERE id = 2")) {
                        assertTrue(rows.next());
                        expected = rows.getString(1) + "|a   b|2";
                    }
                    final List<String> columns = List.of(literal + " AS label", "'a   b' AS note", "id");
                    final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + "|" + row.getString(2) + "|" + row.getLong(3);
                    try (var named = dao.prepareNamedQuery(columns, second);
                         var rows = dao.stream(columns, second, mapper)) {
                        assertEquals(List.of(expected), named.list(mapper), literal);
                        assertEquals(List.of(expected), rows.toList(), literal);
                        assertEquals(List.of(expected), dao.list(columns, second, mapper), literal);
                    }
                }
            }
        }
    }

    @Test
    void hsqldbDoesNotJoinStringsAcrossControlSeparators() throws SQLException {
        final var source = newHsqlSource("control_separators");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            for (char separator = 0x1C; separator <= 0x1F; separator++) {
                // Java treats these controls as whitespace, but HSQLDB rejects the expression.
                // Dropping the separator would turn a malformed condition into a match.
                final String text = "'a'" + separator + "'b\\' = 'ab\\'";
                assertThrows(SQLException.class, () -> statement.executeQuery("SELECT id FROM wrapped_limit_row WHERE " + text));
                assertThrows(SQLException.class, () -> dao.count(Filters.expr(text)));
            }
        }
    }

    @Test
    void hsqldbInvalidTokensAfterARewrittenLiteralDoNotDisappear() throws SQLException {
        final var source = newHsqlSource("literal_suffix");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final String prefix = "id = 2 AND 'a\\' = 'a\\' AND ";
            // A leading underscore alone is not a character-set introducer. Keep a malformed
            // operand for the database to reject, and reject an unfinished rewrite before execution.
            for (final String suffix : List.of("_UTF8", "_PUBLIC.X = 2")) {
                assertThrows(SQLException.class, () -> statement.executeQuery("SELECT id FROM wrapped_limit_row WHERE " + prefix + suffix));
                assertThrows(SQLException.class, () -> dao.count(Filters.expr(prefix + suffix)));
            }
            for (final String suffix : List.of("'unfinished", "_UTF8 'unfinished", "'start' 'unfinished")) {
                final var predicate = Filters.expr(prefix + suffix);
                assertThrows(IllegalArgumentException.class, () -> dao.count(predicate));
                assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate));
            }
            assertEquals(1, dao.count(Filters.expr(prefix + "_UTF8 'x' = 'x'")));
        }
    }

    @Test
    void hsqldbLongLiteralsKeepTheirGeneratedColumnLabels() throws SQLException {
        final var source = newHsqlSource("literal_labels");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final String expected = "MiXeD" + "x".repeat(512) + "o'Neil\\";
            final String text = "'" + expected.replace("'", "''") + "'";
            for (final NamingPolicy policy : List.of(NamingPolicy.SNAKE_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE)) {
                final var settings = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).namingPolicy(policy).build();
                final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, settings);
                for (final String expression : List.of(text, "N" + text, text + " AS LABEL", text + " UESCAPED", "N" + text + " mixedAlias")) {
                    final String label;
                    try (var direct = statement.executeQuery("SELECT " + expression + " FROM wrapped_limit_row WHERE id = 2")) {
                        label = direct.getMetaData().getColumnLabel(1);
                    }
                    // If the builder treats the Unicode prefix as a property, the generated alias exceeds 128 characters.
                    try (var named = dao.prepareNamedQuery(List.of(expression), Filters.eq("id", 2L))) {
                        assertEquals(List.of(label + ":" + expected), named.list(row -> row.getMetaData().getColumnLabel(1) + ":" + row.getString(1)),
                                policy.name());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "HSQLDB", "H2", "H2;DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE" })
    void unicodeEscapesAndImplicitAliasesKeepTheDriversColumnLabels(final String database) throws SQLException {
        final List<String> expressions = new ArrayList<>(List.of("'path\\' ŰÉg", "'a\\' öß", "'a\\' Űű$", "N'path\\' mixedAlias", " 'a' 'b\\' UESCAPED",
                "'dir.name\\' simpleLabel", "'dir.name\\' AS item_label", "N'path\\' A\u017fc", "N'path\\' DE\u017fC", "U&'path\\' UESCAPE '!'",
                "u&'path\\' uescape '!'", "U&'a\\' '!0041' UESCAPE '!' MixedAlias", "u&'path\\' UESCAPE '!' \"Quoted alias\"",
                "U&'path\\005C' UESCAPE '\\' someName   ", "u&'path\\005C' UESCAPE '\\' AS explicitName"));
        final DataSource source;
        if (database.equals("HSQLDB")) {
            source = newHsqlSource("unicode_labels");
            expressions.add("N'path\\' ŰÉg\u00a0");
            expressions.add("_UTF8 'path\\' ŰÉg");
            expressions.add("_PUBLIC.N'path\\' mixedAlias");
            expressions.add("_PUBLIC.X'path\\' AS item_label");
            expressions.add("N'X\\' AS \u0085MyName");
            expressions.add("U&'X\\' UESCAPE '!' \u0085as\u0085MixedAlias");
            expressions.add("N'X\\'\u180eAs\u180eMixedName\u0085");
            // After a complete UESCAPE clause HSQLDB accepts the same word as the alias.
            expressions.add("u&'X\\005C' UESCAPE '\\' uescape");
            expressions.add("U&'X\\' UESCAPE '!' UESCAPE");
        } else {
            final JdbcDataSource h2 = new JdbcDataSource();
            // The case-preserving configuration still needs every naming policy to find the same ID column.
            h2.setURL("jdbc:h2:mem:unicode_labels_" + UUID.randomUUID() + database.substring(2));
            source = h2;
            expressions.add("N'X\\' Cafe\u0301");
            expressions.add("N'X\\'\u00a0MyName");
            expressions.add("N'X\\'\u00a0As\u00a0mixedLabel\u2007");
            expressions.add("U&'X\\'\u2007UESCAPE\u202f'!' OtherLabel");
            expressions.add("U&'X\\' UESCAPE '!' \u2007as\u202fMixedAlias");
        }
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final Condition second = Filters.eq("id", 2L);
            final Jdbc.RowMapper<String> mapper = row -> row.getMetaData().getColumnLabel(1) + ":" + row.getString(1);
            for (final NamingPolicy policy : List.of(NamingPolicy.SNAKE_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE)) {
                final var settings = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).namingPolicy(policy).build();
                final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, settings);
                for (final String expression : expressions) {
                    // Rewriting the prefix or escape clause can otherwise introduce an extra generated alias.
                    final String expected;
                    try (var direct = statement.executeQuery("SELECT " + expression + " FROM wrapped_limit_row WHERE id = 2")) {
                        assertTrue(direct.next());
                        expected = direct.getMetaData().getColumnLabel(1) + ":" + direct.getString(1);
                    }
                    try (var named = dao.prepareNamedQuery(List.of(expression), second)) {
                        assertEquals(List.of(expected), named.list(mapper), policy + " " + expression);
                    }
                    assertEquals(List.of(expected), dao.list(List.of(expression), second, mapper), policy + " " + expression);
                }
            }
        }
    }

    @Test
    void hsqldbAdjacentStringsAndCommentsCannotChangeTheNamedPredicate() throws SQLException {
        final var source = newHsqlSource("literal_predicate");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build();
            for (final LimitDao dao : List.of(JdbcUtil.createDao(LimitDao.class, source), JdbcUtil.createDao(LimitDao.class, source, dialect))) {
                for (final String text : List.of("'p\\'' q' LIKE '%   %'", "'a\\' /* x */ ' b' LIKE '%  %'", "'a\\' -- x\n' b' LIKE '%  %'",
                        "'a\\' -- x\nignored\r' b' LIKE '%  %'", "_UTF16 /* qualifier */ 'p\\'' q' LIKE '%   %'", "_UTF8 'p\\'' q' LIKE '%   %'")) {
                    try (var direct = statement.executeQuery("SELECT id FROM wrapped_limit_row WHERE id = 2 AND " + text)) {
                        assertFalse(direct.next(), text);
                    }
                    final var cond = Filters.and(Filters.eq("id", 2L), Filters.expr(text));
                    try (var query = dao.prepareNamedQuery(cond)) {
                        assertTrue(query.list(Long.class).isEmpty(), text);
                    }
                    assertEquals(0, dao.count(cond), text);
                }
            }
        }
    }

    @Test
    void flatBlockCommentsCannotHideFiltersOnReadsOrWrites() throws SQLException {
        final var source = newHsqlSource("flat_predicates");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
            statement.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20), (3,'three',30)");
            final var dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build();
            final var type = DaoImplReadOperationsTestSupport.RecordDao.class;
            for (final var dao : List.of(JdbcUtil.createDao(type, source), JdbcUtil.createDao(type, source, dialect))) {
                for (final String comment : List.of("/* first /* second */", "/* path /x/*/", "/* a /* b /* c */")) {
                    // Only the first closing delimiter is significant to HSQLDB. A generic
                    // nested-comment check can reject this SQL or lose the following comparison.
                    final String predicate = "id > 0 " + comment + " AND id = 2";
                    try (var rows = statement.executeQuery("SELECT id FROM coverage_record WHERE " + predicate)) {
                        assertTrue(rows.next(), comment);
                        assertEquals(2L, rows.getLong(1), comment);
                        assertFalse(rows.next(), comment);
                    }
                    final Condition filter = Filters.expr(predicate);
                    try (var named = dao.prepareNamedQuery(filter)) {
                        assertEquals(List.of(2L), named.list(row -> row.getLong("id")), comment);
                    }
                    assertEquals(1, dao.count(filter), comment);
                    assertEquals(1, dao.update("score", Filters.expr("score + 1"), filter), comment);
                    assertEquals(0, dao.delete(Filters.expr(predicate + " AND id <> 2")), comment);
                }
            }
            try (var rows = statement.executeQuery("SELECT score FROM coverage_record ORDER BY id")) {
                for (final int score : List.of(10, 26, 30)) {
                    assertTrue(rows.next());
                    assertEquals(score, rows.getInt(1));
                }
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void flatBlockCommentEndsBeforeTheSecondPredicate() throws SQLException {
        final var source = newHsqlSource("flat_comments");

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build();
            final String literal = "id > 0 /* path /x/* */ AND id=2 -- */\n ORDER BY id";
            for (final LimitDao dao : List.of(JdbcUtil.createDao(LimitDao.class, source), JdbcUtil.createDao(LimitDao.class, source, dialect))) {
                for (final Condition cond : List.of(Filters.expr(literal), wrapped(literal, false), wrapped(literal, true))) {
                    assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                            () -> assertEquals(List.of(2L), firstPage(dao, cond)));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void hsqldbLineCommentsEndAtTheNextCarriageReturnWhenPresent(final boolean configured) throws SQLException {
        final var source = newHsqlSource("mixed_comments");

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = configured
                    ? JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build())
                    : JdbcUtil.createDao(LimitDao.class, source);
            // HSQLDB skips the LF before ORDER BY and resumes at the CR. Only the final predicate is live.
            final String predicate = "id > 0 -- note\n ORDER BY id\r\n AND id = 2";
            assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Filters.expr(predicate)));
            for (final Condition cond : List.of(Filters.expr(predicate), wrapped(predicate, false), wrapped(predicate, true))) {
                assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                        () -> assertEquals(2L, dao.list(cond).get(0).getId()));
            }
            final Condition ordered = Filters.expr("id > 0 -- note\n ) ' LIMIT 1\r\n AND id > 1 ORDER BY id DESC");
            assertAll(() -> assertEquals(2, dao.count(ordered)), () -> assertEquals(3L, dao.findFirst(ordered).get().getId()),
                    () -> assertEquals(List.of(3L, 2L), firstPage(dao, ordered)));
            assertEquals(0, dao.count(Filters.expr("'-- a\nX\r\n' = '-- a\nY\r\n' AND id = 2")));
            assertEquals(1, dao.count(Filters.expr("id > 0 -- note\n AND id = 1")));
        }
    }

    @Test
    void h2ResumesAtALineFeedEvenWithALaterCarriageReturn() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:mixed_comments_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition cond = Filters.expr("id > 0 -- note\n AND id = 2\r\n ORDER BY id");
            assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(List.of(2L), firstPage(dao, cond)),
                    () -> assertEquals(2L, dao.list(cond).get(0).getId()));
        }
    }

    @Test
    void malformedSqlCannotEraseTheRestOfAnUpdateOrDelete() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:malformed_comments_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
            statement.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20), (3,'three',30)");
            final var dao = JdbcUtil.createDao(DaoImplReadOperationsTestSupport.RecordDao.class, source);
            final var misses = Filters.expr("id = 200");
            for (final String suffix : List.of("(4", "'3", "#{x", "12)", "$$value", "ARRAY[1")) {
                final var value = Filters.expr("score + 7 // note\n + " + suffix);
                final var predicate = Filters.expr("id > 0 // note\n AND id = " + suffix);
                // The default builder can flatten the newline and comment out the WHERE clause.
                assertAll(suffix, () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", value, misses)),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", 700, predicate)),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate)),
                        () -> assertEquals(List.of(10, 20, 30), dao.list(Filters.expr("id > 0 ORDER BY id"), rs -> rs.getInt("score"))));
            }
            assertEquals(0, dao.update("score", Filters.expr("score + 7 // note\n + (4)"), misses));
            assertEquals(0, dao.delete(Filters.expr("id > 0 // note\n AND id = 200")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void usingColumnsRespectTheSameCommentRulesAsJoinSources(final boolean configured) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:using_columns_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            statement.execute("ALTER TABLE wrapped_limit_row ADD \"key//part\" INT DEFAULT 5");
            statement.execute("CREATE TABLE matches (id BIGINT, \"key//part\" INT, score INT)");
            statement.executeUpdate("INSERT INTO matches VALUES (1, 4, 10), (2, 5, 20), (3, 5, 30)");
            final LimitDao dao = configured
                    ? JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build())
                    : JdbcUtil.createDao(LimitDao.class, source);
            final var join = Filters.join("matches", Filters.using("id", "\"key//part\""));
            final var valid = Criteria.builder().add(join).where(Filters.lt("score", 30)).build();
            assertEquals(1, dao.count(valid));
            assertEquals(List.of(20), dao.list(List.of("score"), valid, row -> row.getInt(1)));

            // The condition constructor can reject a trailing comment before the DAO sees the join.
            final java.util.function.Supplier<Criteria> invalid = () -> Criteria.builder()
                    .add(Filters.join("matches", Filters.using("id", "\"key//part\" // note\n")))
                    .where(Filters.lt("score", 30))
                    .build();
            assertAll(() -> assertThrows(IllegalArgumentException.class, () -> dao.count(invalid.get())),
                    () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("score"), invalid.get(), row -> row.getInt(1))),
                    () -> assertThrows(IllegalArgumentException.class, () -> dao.stream(List.of("score"), invalid.get(), row -> row.getInt(1)).toList()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void projectionAndJoinSourceCommentsCannotHideAPredicate(final boolean configured) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:projection_comments_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = configured
                    ? JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build())
                    : JdbcUtil.createDao(LimitDao.class, source);
            final var misses = Filters.expr("id = 200");
            final String table = "wrapped_limit_row r // note";
            final var joined = Criteria.builder().add(Filters.join(table, Filters.on("r.id", "wrapped_limit_row.id"))).where("r.id = 200").build();
            final var cross = Criteria.builder().add(Filters.crossJoin(table)).where("r.id = 200").build();
            assertAll(() -> assertThrows(IllegalArgumentException.class, () -> dao.queryForInt("1 // note", misses)),
                    () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1 // note", "id"), misses, rs -> rs.getInt(1))),
                    () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1"), joined, rs -> rs.getInt(1))),
                    () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1"), cross, rs -> rs.getInt(1))));
            assertEquals(List.of("//"), dao.list(List.of("'//'"), Filters.eq("id", 2L), rs -> rs.getString(1)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2OnlyJoinsStringsAcrossSeparatorsTheDriverAccepts(final boolean configured) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:literal_separator_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
            statement.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20)");
            final var type = DaoImplReadOperationsTestSupport.RecordDao.class;
            final var dao = configured ? JdbcUtil.createDao(type, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build())
                    : JdbcUtil.createDao(type, source);

            // H2 rejects these pairs. Flattening a separator to a space would turn the filter into a match.
            for (final String gap : List.of("\u00a0", "\u2007", "\u202f", "/* note */\u00a0 ", "-- note\n", "--note\r\n", "/* note */ -- note\n")) {
                for (final String predicate : List.of("'a'" + gap + "'b' = 'ab'", "N'a\\'" + gap + "'b' = 'a\\b'", "'a'" + gap + "'b\\' = 'ab\\'")) {
                    final String sql = "id = 2 AND " + predicate;
                    assertThrows(SQLException.class, () -> statement.executeQuery("SELECT id FROM coverage_record WHERE " + sql), sql);
                    final var filter = Filters.expr(sql);
                    assertAll(sql, () -> assertThrows(IllegalArgumentException.class, () -> dao.count(filter)),
                            () -> assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(filter)),
                            () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", 700, filter)),
                            () -> assertThrows(IllegalArgumentException.class, () -> dao.delete(filter)));
                }
            }
            assertEquals(List.of(10, 20), dao.list(Filters.expr("id > 0 ORDER BY id"), row -> row.getInt("score")));

            // H2 reads a trailing control character or a long s as part of an identifier.
            // Rewriting it as a UESCAPE clause would turn invalid SQL into a match.
            for (final String literal : List.of("U&'a\\005C' UESCAPE\u0001'\\'", "U&'a\\' UESCAPE\u0001'!'", "U&'a\\005C' UE\u017fCAPE '\\'")) {
                final String sql = literal + " = 'a\\' AND id = 2";
                assertThrows(SQLException.class, () -> statement.executeQuery("SELECT id FROM coverage_record WHERE " + sql), sql);
                assertThrows(SQLException.class, () -> dao.count(Filters.expr(sql)), sql);
                assertThrows(SQLException.class, () -> dao.update("score", 700, Filters.expr(sql)), sql);
            }
            assertEquals(List.of(10, 20), dao.list(Filters.expr("id > 0 ORDER BY id"), row -> row.getInt("score")));

            // The same nonbreaking spaces and dash comments can separate a literal from its UESCAPE clause.
            for (final String gap : List.of("\u00a0", "\u2007", "\u202f", "-- note\n", "/* gap */\u00a0")) {
                final String sql = "U&'a\\005C'" + gap + "UESCAPE" + gap + "'\\' = 'a\\' AND id = 2";
                try (var direct = statement.executeQuery("SELECT id FROM coverage_record WHERE " + sql)) {
                    assertTrue(direct.next(), sql);
                    assertEquals(2L, direct.getLong(1));
                }
                assertEquals(1, dao.count(Filters.expr(sql)), sql);
            }
            for (final String gap : List.of(" ", "\t", "// note\n", "/* -- note */", " /*\u00a0*/ // note\n ")) {
                assertEquals(1, dao.count(Filters.expr("id = 2 AND 'a\\'" + gap + "'b' = 'a\\b'")), gap);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2EscapedProjectionsLeaveNamedBindingsVisible(final boolean configured) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:projection_literal_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = configured
                    ? JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(connection)).build())
                    : JdbcUtil.createDao(LimitDao.class, source);
            final var columns = List.of("E'path\\' AS note", "ID");
            final var second = Filters.eq("id", 2L);
            final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + row.getLong(2);
            try (var named = dao.prepareNamedQuery(columns, second);
                 var rows = dao.stream(columns, second, mapper)) {
                assertEquals(List.of("path\\2"), named.list(mapper));
                assertEquals(List.of("path\\2"), rows.toList());
                assertEquals(List.of("path\\2"), dao.list(columns, second, mapper));
            }
            assertEquals("E'path\\' AS note", columns.get(0));
        }
    }

    @Test
    void h2SlashCommentsLeaveTheNextPredicateAndPageSizeVisible() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:slash_comments_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition cond = Filters.expr("id > 0 // LIMIT 1\n AND id > 1 ORDER BY id DESC");
            assertAll(() -> assertEquals(2, dao.count(cond)), () -> assertEquals(3L, dao.findFirst(cond).get().getId()),
                    () -> assertEquals(List.of(3L, 2L), firstPage(dao, cond)),
                    () -> assertEquals(List.of(1L, 2L), firstPage(dao, Filters.expr("id > 0 ORDER BY id // end"))),
                    () -> assertEquals(List.of(1L), firstPage(dao, Filters.expr("id > 0 ORDER BY id // note\n LIMIT 1"))),
                    () -> assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Filters.expr("id > 0 // ORDER BY id"))));
        }
    }

    @Test
    void groupedCountRespectsTheWholeLiteralPredicate() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:grouped_comments_" + UUID.randomUUID());
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createRows(stmt);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Criteria grouped = Criteria.builder().where(Filters.expr("id > 0 // note\n AND id = 99")).groupBy("id").build();
            assertEquals(0, dao.count(grouped));

            final Criteria oneGroup = grouped.toBuilder().where(Filters.expr("id > 0 /* a /* b */ AND id=2 */")).orderBy("id").limit(1).build();
            assertEquals(1, dao.count(oneGroup));

            // COUNT(*) produces one result per group. Ordering and offsets choose which group to read.
            final Criteria byParity = Criteria.builder()
                    .where(Filters.and(Filters.expr("id > 0 // note\n AND id < 4")))
                    .groupBy(Filters.expr("MOD(id, 2)"))
                    .orderBy(Filters.expr("MOD(id, 2) DESC"))
                    .build();
            assertEquals(2, dao.count(byParity));
            assertEquals(1, dao.count(byParity.toBuilder().limit(1, 1).build()));
            assertEquals(0, dao.count(byParity.toBuilder().limit(1, 2).build()));
        }
    }

    @Test
    void singleChildJunctionsKeepTheirOuterLimitAndDropItForCounts() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:junction_comments_" + UUID.randomUUID());
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createRows(stmt);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition literal = Filters.expr("id > 0 --note\n ORDER BY id LIMIT 1 OFFSET 1");
            assertAll(() -> assertEquals(3, dao.count(literal)), () -> assertEquals(3, dao.count(Filters.and(literal))),
                    () -> assertEquals(3, dao.count(Filters.where(Filters.or(literal)))),
                    () -> assertEquals(2L, dao.findOnlyOne(Filters.and(Filters.or(literal))).get().getId()),
                    () -> assertEquals(List.of(2L), firstPage(dao, Criteria.builder().where(Filters.and(literal)).build())));

            final Condition bound = Filters.and(Filters.gt("id", 0L), Filters.expr("id > 0 // ignored\n AND id >= 2"));
            assertEquals(List.of(2L, 3L), firstPage(dao, Criteria.builder().where(bound).orderBy("id").build()));
            assertEquals(2L, dao.findFirst(bound).get().getId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "'path\\'", "E'path\\'", "E'a\\''b'", "$$ -- ( $$", "\u00a0$$ -- ( $$", "\u3000$$ LIMIT 1 $$" })
    void countsUseTheDatabaseQuoteRulesWhenDialectScansDisagree(final String literal) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:count_quotes_" + UUID.randomUUID());
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createRows(stmt);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition condition = Filters.expr("id > 0 AND " + literal + " IS NOT NULL AND id >= 2 ORDER BY id LIMIT 1 OFFSET 1");
            assertEquals(2, dao.count(condition));
            assertEquals(3L, dao.findOnlyOne(condition).get().getId());
            assertEquals(List.of(3L), firstPage(dao, condition));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 3, 4 })
    void h2EscapeStringLeavesTheFollowingLiteralAndLimitIntact(final int backslashes) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:escaped_quotes_" + UUID.randomUUID());
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createRows(stmt);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final String expression = "LENGTH(E'path" + "\\".repeat(backslashes) + "' || '/* x */')";
            final String predicate = expression + " = " + (11 + (backslashes + 1) / 2) + " AND id >= 2";
            final Condition condition = Filters.expr(predicate + " ORDER BY id DESC LIMIT 1");
            assertEquals(2, dao.count(condition));
            assertEquals(List.of(3L), firstPage(dao, condition));
            assertEquals(3L, dao.findOnlyOne(condition).get().getId());
        }
    }

    @Test
    void nestedCommentStillHidesPredicatesAndHashCharactersOnH2() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:nested_comments_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition cond = Filters.expr("id > 0 /* # /* inner */ AND id=1 */ AND id=2 ORDER BY id");
            assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                    () -> assertEquals(List.of(2L), firstPage(dao, cond)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "LIMIT CAST(1 AS INTEGER)", "LIMIT ABS(1)", "LIMIT /* count */ ABS /* arg */ (1)", "OFFSET ABS(1) ROWS",
            "LIMIT CASE WHEN 1 = 1 THEN 1 ELSE 2 END" })
    void preservesExpressionRowCounts(final String clause) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:expression_limit_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final String literal = "id >= 2 ORDER BY id " + clause;
            final long expected = clause.startsWith("OFFSET") ? 3L : 2L;
            for (final Condition cond : List.of(Filters.expr(literal), wrapped(literal, false), wrapped(literal, true))) {
                assertAll(() -> assertEquals(expected, dao.findOnlyOne(cond).get().getId()), () -> assertEquals(List.of(expected), firstPage(dao, cond)));
            }
            assertEquals(2, dao.count(Filters.expr("id >= 2 " + clause)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "ARRAY[ARRAY[1]]", "ARRAY[']']", "ARRAY[ARRAY['] LIMIT 9']][1][1]" })
    void readsOuterClausesAfterArrays(final String array) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:array_limit_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final String ordered = array + " IS NOT NULL ORDER BY id";
            final Condition limited = Filters.expr(ordered + " LIMIT 1");
            assertAll(() -> assertEquals(1L, dao.findOnlyOne(limited).get().getId()), () -> assertEquals(List.of(1L), firstPage(dao, limited)),
                    () -> assertEquals(List.of(1L, 2L), firstPage(dao, Filters.expr(ordered))), () -> assertEquals(3, dao.count(limited)));
        }
    }

    @ParameterizedTest(name = "criteria={0}")
    @ValueSource(booleans = { false, true })
    void preservesAnOuterLiteralLimitButStillLimitsQueriesWithASubquery(final boolean useCriteria) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:wrapped_limit_" + UUID.randomUUID());

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createRows(statement);

            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source);
            final Condition outer = wrapped("id > 0 ORDER BY id DESC LIMIT 1 OFFSET 1", useCriteria);
            final Condition nested = wrapped("id IN (SELECT id FROM wrapped_limit_row ORDER BY id LIMIT 3) ORDER BY id DESC", useCriteria);

            assertAll(() -> assertTrue(dao.exists(outer)), () -> assertEquals(2L, dao.findOnlyOne(outer).get().getId()),
                    () -> assertEquals(List.of(2L), firstPage(dao, outer)), () -> assertEquals(List.of(3L, 2L), firstPage(dao, nested)));
        }
    }
}
