package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;

class DaoImplRowLimitTest extends DaoImplAnnotatedQueryTestSupport {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void findFirst_sqlServerOnlyAddsFetchToOrderedQueries(final boolean ordered) throws SQLException {
        final LimitDao dao = dialect("Microsoft SQL Server");
        final Condition condition = ordered ? Filters.expr("id > 3 ORDER BY id DESC") : Filters.gt("id", 3L);

        assertTrue(dao.findFirst(condition).isEmpty());

        final String sql = preparedSql();
        if (ordered) {
            assertTrue(sql.contains("WHERE ID > 3 ORDER BY ID DESC OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY"), sql);
        } else {
            assertFalse(sql.contains("OFFSET"), sql);
            assertFalse(sql.contains("FETCH"), sql);
            verify(statement).setLong(1, 3L);
        }
    }

    @Test
    void findOnlyOne_promotesOrderOnlyPredicateAndKeepsGroupingAndExplicitLimit() throws SQLException {
        final LimitDao dao = dialect("H2");
        final var order = Filters.expr("ORDER /* outer /* inner */ */ BY id DESC");
        final Criteria grouped = Criteria.builder().where(order).groupBy("id").having("id < 3").limit(1).build();

        assertTrue(dao.findOnlyOne(grouped).isEmpty());

        final String sql = preparedSql();
        assertTrue(sql.endsWith("GROUP BY ID HAVING ID < 3 ORDER BY ID DESC LIMIT 1"), sql);
        assertFalse(sql.contains("WHERE"), sql);
        assertEquals(order, grouped.where().condition());
    }

    @Test
    void findOnlyOne_nestedCommentsUseCurrentDatabaseWhenDialectIsUnspecified() throws SQLException {
        final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().build());
        final String predicate = "id > 0 /* outer /* inner */ LIMIT 99 */ ORDER /* outer /* inner */ */ BY id";

        assertTrue(dao.findOnlyOne(Filters.where(Filters.expr(predicate))).isEmpty());

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 ORDER BY ID LIMIT 2"), sql);
        assertFalse(sql.contains("99"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "/*+", "/*!" })
    void count_unconfiguredDialectMasksNestedCommentsEvenWithoutOuterPaging(final String opener) throws SQLException {
        final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().build());
        final String text = "score >= 3 " + opener + " outer /* inner */ LIMIT 1 */ AND id < 10";
        final var predicate = Filters.expr(text);

        assertEquals(0, dao.count(Filters.where(predicate)));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE SCORE >= 3 AND ID < 10"), sql);
        assertEquals(text, predicate.literal());
    }

    @ParameterizedTest
    @ValueSource(strings = { "H2", "PostgreSQL", "Microsoft SQL Server" })
    void count_nestedCommentsWithSpecialPrefixesDoNotLeakSqlIntoThePredicate(final String product) throws SQLException {
        final LimitDao dao = dialect(product);
        final String predicate = "id > 0 /*+ outer /* inner */ ORDER BY score */ AND score < 8 /*! a /* b */ LIMIT 1 */ ORDER BY id";

        assertEquals(0, dao.count(Filters.expr(predicate)));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 AND SCORE < 8"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB", "Oracle" })
    void count_flatCommentsEndAtTheFirstClosingDelimiter(final String product) throws SQLException {
        final LimitDao dao = dialect(product);
        assertEquals(0, dao.count(Filters.expr("id > 0 /* first /* second */ AND score < 8 ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 AND SCORE < 8"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "LIMIT 7", "ORDER BY id LIMIT 7", "id > 0 LIMIT 7", "id > 0 ORDER BY id LIMIT 7" })
    void findFirst_literalLimitIsNeverDuplicated(final String literal) throws SQLException {
        final LimitDao dao = dialect("H2");

        assertTrue(dao.findFirst(Filters.expr(literal)).isEmpty());

        final String sql = preparedSql();
        assertTrue(sql.endsWith(literal.toUpperCase(Locale.ROOT)), sql);
        assertEquals(sql.indexOf("LIMIT"), sql.lastIndexOf("LIMIT"), sql);
        assertFalse(sql.contains("WHERE LIMIT"), sql);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("countConditions")
    void count_stripsOnlyOuterOrderingAndPaging(final Condition condition, final String expectedTail) throws SQLException {
        final LimitDao dao = dialect("H2");
        when(rows.next()).thenReturn(true, false);
        when(rows.getLong(1)).thenReturn(16L);

        assertEquals(16, dao.count(condition));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("FROM COVERAGE_RECORD" + expectedTail), sql);
        verify(rows).close();
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "LIMIT CASE WHEN 1 = 1 THEN 2 ELSE 4 END", "OFFSET dbo.page_start(1) ROWS", "LIMIT _app.rows_to_keep(3)",
            "LIMIT app.\"rowCount\"(1)", "LIMIT $2$rows(1)", "LIMIT ALL", "OFFSET 7 ROWS FETCH NEXT 2 ROWS ONLY", "FETCH FIRST 3 ROWS ONLY", "LIMIT :pageSize",
            "LIMIT :_page_2", "OFFSET $12 ROWS", "LIMIT #{pageSize}", "LIMIT '9'", "OFFSET :skip_2 ROWS FETCH FIRST 1 ROW ONLY",
            "LIMIT app /* schema */ . sizes /* method */ . size4(3)", "LIMIT $2_limit$4(3)", "FETCH NEXT 2 ROWS ONLY", "LIMIT \"pageSize\"()", "OFFSET $1",
            "LIMIT ? OFFSET ?", "OFFSET 0 FETCH FIRST 1 ROW ONLY" })
    void count_keepsPredicateWhenRemovingAnExpressionBasedLimit(final String suffix) throws SQLException {
        final LimitDao dao = dialect("PostgreSQL");

        assertEquals(0, dao.count(Filters.expr("score >= 10 " + suffix)));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE SCORE >= 10"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "-- LIMIT 1\r", "# ORDER BY score\n", "--\u007f LIMIT 1\r\n", "# LIMIT 1\r" })
    void count_mySqlLineCommentsEndBeforeTheNextPredicate(final String comment) throws SQLException {
        final LimitDao dao = dialect("MySQL");
        assertEquals(0, dao.count(Filters.expr("id > 0 " + comment + "AND score > 3 ORDER BY id DESC")));
        assertTrue(preparedSql().endsWith("WHERE ID > 0 AND SCORE > 3"));
    }

    @ParameterizedTest
    @MethodSource("quotedPageSizes")
    void count_removesPagingWithAQuotedFunctionName(final String product, final String suffix) throws SQLException {
        final LimitDao dao = dialect(product);
        assertEquals(0, dao.count(Filters.expr("score > 10 " + suffix)));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE SCORE > 10"), sql);
    }

    private static Stream<Arguments> quotedPageSizes() {
        return Stream.of(Arguments.of("Microsoft SQL Server", "OFFSET [dbo].[skip](1) ROWS"), Arguments.of("MySQL", "LIMIT `app`.`rows`(4)"),
                Arguments.of("PostgreSQL", "OFFSET \"schema\".\"skip\"(1) ROWS"));
    }

    @Test
    void count_mySqlMinusFollowedByNegationRemainsArithmetic() throws SQLException {
        final LimitDao dao = dialect("MySQL");
        assertEquals(0, dao.count(Filters.expr("id--score > 0 ORDER BY id DESC")));
        assertTrue(preparedSql().endsWith("WHERE ID- -SCORE > 0"));
    }

    @ParameterizedTest(name = "{0} predicate {index}")
    @MethodSource("predicatesContainingClauseTokens")
    void count_preservesQuotedAndNestedClausesBeforeTheOuterOrder(final String product, final String predicate) throws SQLException {
        final LimitDao dao = dialect(product);
        assertEquals(0, dao.count(Filters.expr(predicate + " ORDER BY id DESC")));

        final String expected = predicate.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE " + expected), sql);
    }

    private static Stream<Arguments> predicatesContainingClauseTokens() {
        return Stream.of(Arguments.of("MySQL", "name = 'a\\' LIMIT 3'"), Arguments.of("MySQL", "`order\\by` = 0"),
                Arguments.of("H2", "id > 0 // FETCH FIRST 2 ROWS ONLY\rAND score > 1"),
                Arguments.of("Microsoft SQL Server", "[fetch]]next] > 0 AND [offset] > 1"),
                Arguments.of("PostgreSQL", "score::int > 0 AND scores[1:3] = ARRAY[1, 2, 3]"),
                Arguments.of("PostgreSQL", "id > COALESCE((SELECT MAX(k) FROM scores WHERE score > 1), 0)"),
                Arguments.of("PostgreSQL", "name = $tag_1$'ORDER BY score' LIMIT 4$tag_1$"), Arguments.of("PostgreSQL", "name = 'it''s LIMIT 8'"),
                Arguments.of("PostgreSQL", "id = ANY(ARRAY[1, (SELECT score FROM ratings ORDER BY score LIMIT 1)])"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "LIMIT NULL", "LIMIT (3 + 2)", "OFFSET @pageSize ROWS", "OFFSET +5", "LIMIT -1" })
    void ambiguousPagination_isRespectedWithoutCuttingTheCountPredicate(final String clause) throws SQLException {
        final LimitDao dao = dialect("PostgreSQL");
        final String predicate = "score >= 10 " + clause;
        final String tail = "WHERE " + predicate.toUpperCase(Locale.ROOT);
        assertTrue(dao.findFirst(Filters.expr(predicate)).isEmpty());
        assertEquals(0, dao.count(Filters.expr(predicate)));

        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture());
        for (final String query : sql.getAllValues()) {
            assertTrue(query.strip().toUpperCase(Locale.ROOT).endsWith(tail), query);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "UNION", "UNION ALL", "INTERSECT", "EXCEPT", "MINUS" })
    void count_preservesOrderingAndLimitsBelongingToACompoundQuery(final String operator) throws SQLException {
        final LimitDao dao = dialect("H2");
        final String predicate = "id > 0 " + operator + " SELECT id FROM pending ORDER BY id LIMIT 4";

        assertEquals(0, dao.count(Filters.expr(predicate)));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void count_retainsBoundPredicateWithAndWithoutStructuredPagination(final boolean paginated) throws SQLException {
        final LimitDao dao = dialect("H2");
        final var predicate = Filters.gt("score", 30);
        final Condition condition = paginated ? Criteria.builder().where(predicate).orderBy("id").limit(5).build() : Filters.where(predicate);
        assertEquals(0, dao.count(condition));

        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE SCORE > ?"), sql);
        verify(statement).setInt(1, 30);
    }

    private static Stream<Arguments> countConditions() {
        final var predicate = Filters.expr("id > 0 ORDER BY id DESC LIMIT 2");
        // A nested comment hides ORDER BY from the clause builder until the dialect-aware scan.
        final var orderOnly = Filters.expr("ORDER /* outer /* inner */ */ BY id");
        return Stream.of(Arguments.of(Filters.limit(2), ""), Arguments.of(Filters.orderBy("id"), ""), Arguments.of(predicate, " WHERE ID > 0"),
                Arguments.of(Filters.where(predicate), " WHERE ID > 0"), Arguments.of(Criteria.builder().where(predicate).build(), " WHERE ID > 0"),
                Arguments.of(orderOnly, ""), Arguments.of(Filters.where(orderOnly), ""), Arguments.of(Criteria.builder().where(orderOnly).build(), ""),
                Arguments.of(Filters.expr("score > 20"), " WHERE SCORE > 20"), Arguments.of(Filters.where(Filters.expr("id > 0")), " WHERE ID > 0"),
                Arguments.of(Criteria.builder().where("id > 0").build(), " WHERE ID > 0"),
                Arguments.of(Criteria.builder().where("id > 0").orderBy("id").build(), " WHERE ID > 0"),
                Arguments.of(Criteria.builder().where("id > 0").orderBy("id").limit(2).build(), " WHERE ID > 0"),
                Arguments.of(Criteria.builder().where("id > 0").groupBy("id").having("id < 3").orderBy("id").limit(2).build(),
                        " WHERE ID > 0 GROUP BY ID HAVING ID < 3 ORDER BY ID LIMIT 2"),
                Arguments.of(Filters.expr("id IN (SELECT id FROM other ORDER BY id LIMIT 3) ORDER BY score"),
                        " WHERE ID IN (SELECT ID FROM OTHER ORDER BY ID LIMIT 3)"),
                Arguments.of(Filters.expr("id > 0 GROUP BY id ORDER BY id LIMIT 2"), " WHERE ID > 0 GROUP BY ID ORDER BY ID LIMIT 2"));
    }

    private LimitDao dialect(final String product) throws SQLException {
        final var dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build();
        return JdbcUtil.createDao(LimitDao.class, source, dialect);
    }

    private String preparedSql() throws SQLException {
        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        return sql.getValue().strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    @DaoConfig(addLimitForSingleQuery = true)
    public interface LimitDao extends ReadOnlyDao<Record, LimitDao> {
    }
}
