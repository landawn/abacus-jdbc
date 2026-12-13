package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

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
            // The builder accepts this as a predicate until H2's nested comment is removed.
            final Criteria ordered = Criteria.builder().where(Filters.expr("ORDER /* outer /* inner */ */ BY id DESC")).build();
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
    void flatBlockCommentEndsBeforeTheSecondPredicate() throws SQLException {
        final org.hsqldb.jdbc.JDBCDataSource source = new org.hsqldb.jdbc.JDBCDataSource();
        source.setUrl("jdbc:hsqldb:mem:flat_comments_" + UUID.randomUUID() + ";shutdown=true");
        source.setUser("sa");
        source.setPassword("");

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
