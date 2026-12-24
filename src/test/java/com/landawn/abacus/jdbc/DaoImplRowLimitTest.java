package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.Strings;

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
        final var order = Filters.expr("ORDER // hidden\n BY id DESC");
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

        // Clause constructors reject a MySQL executable comment whose body holds another comment opener; pass bare expr for "/*!".
        assertEquals(0, dao.count("/*!".equals(opener) ? predicate : Filters.where(predicate)));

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
    @ValueSource(strings = { "MySQL", "MariaDB", "Oracle", "HSQL Database Engine", "SQLite" })
    void count_flatCommentsEndAtTheFirstClosingDelimiter(final String product) throws SQLException {
        final LimitDao dao = dialect(product);
        assertEquals(0, dao.count(Filters.expr("id > 0 /* first /* second */ AND score < 8 ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 AND SCORE < 8"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB" })
    void executableCommentsCannotBeDiscardedFromGeneratedStatements(final String product) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn(product);
        final var sqlDialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "10")).build();
        for (final var dao : List.of(create(RecordDao.class), JdbcUtil.createDao(RecordDao.class, source, sqlDialect))) {
            for (final String comment : List.of("/*! AND id = 2 */", "/*!80000 AND id = 2 */", "/*M!100100 AND id = 2 */", "/*! AND id = 2 /* note */")) {
                // The builder can drop an executable comment, changing the rows affected by a write.
                final var predicate = Filters.expr("id > 0 " + comment);
                assertThrows(IllegalArgumentException.class, () -> dao.count(predicate), comment);
                assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate).close(), comment);
                assertThrows(IllegalArgumentException.class, () -> dao.update("score", 9, predicate), comment);
                assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate), comment);
                assertThrows(IllegalArgumentException.class, () -> dao.update("score", Filters.expr("score " + comment), Filters.eq("id", 1L)), comment);
            }
        }
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB", "Oracle" })
    void anAmbiguousHintCannotHideALaterComparison(final String product) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn(product);
        for (final var dao : List.of(create(LimitDao.class), dialect(product))) {
            // Flattening this newline can move the last comparison into the line comment.
            final var expression = Filters.expr("id > 0 /*+ INDEX(k) /* path */ AND id = 2 -- */\n AND score > 3");
            assertThrows(IllegalArgumentException.class, () -> dao.count(expression));
            assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(expression).close());
        }
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB" })
    void executableMarkersInsideQuotedValuesRemainData(final String product) throws SQLException {
        final LimitDao dao = dialect(product);
        assertEquals(0, dao.count(Filters.expr("name = '/*! OR /*M! */' /*+ INDEX(k) */ AND id = 2 ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.contains("WHERE NAME = '/*! OR /*M! */'"), sql);
        assertTrue(sql.endsWith("AND ID = 2"), sql);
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
    void count_mySqlLineCommentsEndAtLineFeedOrEndOfSql(final String comment) throws SQLException {
        final LimitDao dao = dialect("MySQL");
        assertEquals(0, dao.count(Filters.expr("id > 0 " + comment + "AND score > 3 ORDER BY id DESC")));
        // MY_LEX_COMMENT in MySQL's sql/sql_lex.cc stops at LF or the end of SQL. A bare CR hides the next predicate.
        final String sql = preparedSql();
        assertTrue(sql.endsWith(comment.endsWith("\r") ? "WHERE ID > 0" : "WHERE ID > 0 AND SCORE > 3"), sql);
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
    void dialectDetectionBorrowsTheActiveTransactionConnection() throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        when(source.getConnection()).thenReturn(connection).thenThrow(new SQLException("only one connection available"));
        try (SqlTransaction transaction = JdbcUtil.beginTransaction(source);
             var rows = dao.stream(Filters.expr("id > 0 // note\n AND id = 2"), (Jdbc.RowMapper<Long>) rs -> rs.getLong(1))) {
            assertTrue(rows.toList().isEmpty());
            assertEquals("H2", JdbcUtil.getDBProductInfo(source).name());
            verify(source).getConnection();
            verify(connection, times(0)).close();
            transaction.commit();
        }
        verify(connection).close();
    }

    @Test
    void fixedSourceRetriesFailedProductLookupsAndReusesSuccessfulOnes() throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        when(database.getDatabaseProductName()).thenThrow(new SQLException("metadata unavailable")).thenReturn("H2");
        final Condition predicate = Filters.expr("id > 0 // note\n AND score > 3");
        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> dao.count(predicate));
        assertEquals(0, dao.count(predicate));
        assertTrue(dao.findFirst(predicate).isEmpty());
        assertEquals(0, dao.count(Filters.expr("id > 0 /* outer /* inner */ */ AND score > 3")));
        verify(database, times(2)).getDatabaseProductName();
    }

    @Test
    void h2RejectsAnUnfinishedContinuationOfAStringBeforePreparation() throws SQLException {
        final LimitDao dao = dialect("H2");
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(List.of("id"), Filters.expr("name = 'C:\\' 'unfinished")).close());
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void h2KeepsSubtractionAfterATypedLiteralWhenNormalizingThePredicate() throws SQLException {
        final LimitDao dao = dialect("H2");
        final String arithmetic = "DATE '2026-01-03' - 1 = DATE '2026-01-02'";
        final Condition where = Filters.and(Filters.expr("name = 'C:\\' AND " + arithmetic), Filters.eq("id", 2L));
        try (var query = dao.prepareNamedQuery(List.of("id"), where)) {
            final String sql = preparedSql();
            assertTrue(sql.contains(arithmetic), sql);
            assertTrue(sql.contains("ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2JsonKeepsItsEscapesAndTheFollowingBinding(final boolean configured) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:json_literals_" + UUID.randomUUID());
        try (var conn = db.getConnection();
             var setup = conn.createStatement()) {
            setup.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(500), score INT)");
            setup.execute("INSERT INTO coverage_record (id) VALUES (1), (2)");
            final RecordDao dao = configured
                    ? JdbcUtil.createDao(RecordDao.class, db, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(RecordDao.class, db);
            final Condition second = Filters.eq("id", 2L);

            // H2 joins adjacent strings before parsing JSON. A segment can end halfway through an escape.
            for (final String expression : List.of("JSON $$[\"a\\nb\"]$$", "JSON $${\"path\":\"C:\\\\tmp\"}$$", "JSON $$\"O'Brien\\\\'s ? :id\"$$",
                    "JSON '\"abc\\' 'n\"'", "JSON '\"abc\\' '\\''s ? :id\"'", "JSON '\"abc\\\\''s\"'")) {
                final String expected;
                try (var rows = setup.executeQuery("SELECT " + expression)) {
                    assertTrue(rows.next());
                    expected = rows.getString(1);
                }
                try (var query = dao.prepareNamedQuery(List.of(expression + " AS txt", "id"), second)) {
                    assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                }
                assertEquals(1, dao.update("name", Filters.expr(expression), second), expression);
                assertEquals(expected, dao.queryForString("name", 2L).get(), expression);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "q' text '", "nq'\ttext\t'" })
    void oracleRejectsWhitespaceDelimitersBeforePreparation(final String literal) throws SQLException {
        final LimitDao dao = dialect("Oracle");
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(List.of(literal + " AS txt"), Filters.eq("id", 2L)).close());
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void oracleLiteralWithASupplementaryDelimiterRetainsEmbeddedApostrophes() throws SQLException {
        final LimitDao dao = dialect("Oracle");
        final String delimiter = "\uD83D\uDE01";
        final String value = "q'" + delimiter + "O'Brien''s" + delimiter + "'";
        assertEquals(0, dao.count(Filters.expr("name = " + value + " ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE NAME = 'O''BRIEN''''S'"), sql);
    }

    @Test
    void defaultOracleCountRetainsQuotedClausesAndTheRestOfThePredicate() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("Oracle");
        final LimitDao dao = create(LimitDao.class);
        final String literal = "q'[a' ORDER BY id 'b]'";
        assertEquals(0, dao.count(Filters.expr("name = " + literal + " AND score = 3 ORDER BY score")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE NAME = 'A'' ORDER BY ID ''B' AND SCORE = 3"), sql);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void oracleAlternativeQuotationKeepsCommentsAndApostrophesInsideTheLiteral(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("Oracle");
        final LimitDao dao = configured ? dialect("Oracle") : create(LimitDao.class);
        final String literal = "nq'!a' --literal /* x */ 'b!'";
        final String projection = "q'{a' /* column */ 'b}' AS label";
        assertTrue(dao.list(List.of(projection), Filters.and(Filters.expr("name = " + literal), Filters.eq("score", 3)), rs -> rs.getString(1)).isEmpty());
        final String sql = preparedSql();
        assertTrue(sql.contains("'A'' /* COLUMN */ ''B' AS LABEL"), sql);
        assertTrue(sql.contains("NAME = N'A'' --LITERAL /* X */ ''B'"), sql);
        assertTrue(sql.contains("SCORE = ?"), sql);
        verify(statement).setInt(1, 3);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void oracleAlternativeQuotesKeepBackslashesAndParameterText(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("Oracle");
        final LimitDao dao = configured ? dialect("Oracle") : create(LimitDao.class);
        // A backslash before a quote must not expose the rest of the string to the named parser.
        try (var query = dao.prepareNamedQuery(List.of("q'[text\\' :extra]' AS label", "nq'!a\\' ? :id\\!' AS other"), Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertTrue(sql.contains(":EXTRA"), sql);
            assertTrue(sql.contains("? :ID"), sql);
            assertTrue(sql.endsWith("WHERE ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteRewrittenStringsRemainSeparateFromAdjacentKeywords(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        final List<String> columns = List.of("CASE WHEN id=2 THEN'abc\\' ELSE'other\\' END AS label", "(SELECT'xyz\\') AS value",
                "name IS DISTINCT FROM'abc\\' AS changed", "name LIKE'abc%\\' AS matched", "name GLOB'abc*\\' AS found");
        try (var query = dao.prepareNamedQuery(columns, Filters.eq("id", 2L))) {
            // The opening apostrophe originally separated the tokens. Joining them would call SELECTREPLACE, etc.
            final String sql = preparedSql();
            for (final String keyword : List.of("THEN", "ELSE", "SELECT", "FROM", "LIKE", "GLOB")) {
                assertTrue(sql.contains(keyword + " REPLACE("), sql);
            }
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteDistinctFromTakesAnOperandEvenInsideASubquery(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        final String predicate = "name IS NOT DISTINCT FROM 'x\\' OR id IN (SELECT id FROM 'items\\' WHERE name IS DISTINCT/**/FROM 'y\\')";
        try (var query = dao.prepareNamedQuery(List.of("name IS DISTINCT FROM 'z\\' AS changed"), Filters.expr(predicate))) {
            final String sql = preparedSql();
            // [x\] is a column name. If it exists the same mistake can silently change the rows of an UPDATE.
            for (final String value : List.of("X", "Y", "Z")) {
                assertTrue(sql.contains("REPLACE('" + value + "\\\\'"), sql);
            }
            assertTrue(sql.contains("FROM [ITEMS\\]"), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 'p\\'.x FROM 'p\\'", "SELECT x FROM ('p\\')", "SELECT x FROM items, 'p\\'", "SELECT x FROM (items, 'p\\') WHERE id = x",
            "SELECT x FROM other JOIN 'p\\' ON x = id", "SELECT x FROM ((SELECT id FROM another), 'p\\') WHERE id = x" })
    void sqliteTableNamesKeepIdentifierSyntax(final String nested) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = create(LimitDao.class);
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", new SubQuery(nested, List.of())))) {
            final String sql = preparedSql();
            assertTrue(sql.contains(nested.replace("'p\\'", "[p\\]").toUpperCase(Locale.ROOT)), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteStructuredTablesAndFunctionArgumentsUseDifferentQuoting(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        final SubQuery sub = new SubQuery("'items\\'", "x", Filters.eq("x", 1L));
        final Criteria criteria = Criteria.builder().add(Filters.crossJoin("'joined\\'")).where(Filters.in("id", sub)).build();
        try (var query = dao.prepareNamedQuery(List.of("coalesce(name, 'fallback\\') AS label"), criteria)) {
            final String sql = preparedSql();
            assertTrue(sql.contains("CROSS JOIN [JOINED\\]"), sql);
            assertTrue(sql.contains("FROM [ITEMS\\]"), sql);
            assertTrue(sql.contains("REPLACE('FALLBACK\\\\"), sql);
            verify(statement).setLong(1, 1L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { ":xyz\\", "?\\", ":id\\", "a]b\\" })
    void sqliteQuotedAliasKeepsParameterLikeText(final String name) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = create(LimitDao.class);
        try (var query = dao.prepareNamedQuery(List.of("id '" + name + "'"), Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("'" + name.toUpperCase(Locale.ROOT) + "'"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "name LIKE 'tw%\\'", "name GLOB 'tw*\\'", "name LIKE 'tw%' ESCAPE '\\'", "name LIKE 'tw\\_%' ESCAPE '\\' COLLATE NOCASE",
            "name LIKE 'tw\\''a%'", "name LIKE 'tw%\\' LIMIT 4", "name GLOB 'tw*\\' ORDER BY id",
            "name LIKE 'tw%' ESCAPE '\\' ORDER BY id DESC LIMIT 120 OFFSET 30" })
    void sqliteCanUseAnIndexOnATrailingPatternOrEscape(final String predicate) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = create(LimitDao.class);
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.expr(predicate))) {
            // A function call on the right of LIKE or GLOB prevents SQLite's range search.
            final String sql = preparedSql();
            assertTrue(sql.endsWith(predicate.toUpperCase(Locale.ROOT)), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "name LIKE 'tw:inside%\\' AND id = :requested", "id = :requested AND name LIKE 'tw\\'' :inside%'" })
    void sqlitePatternsKeepMarkerTextSeparateFromRealBindings(final String predicate) throws SQLException {
        final LimitDao dao = dialect("SQLite");
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.expr(predicate))) {
            query.setLong("requested", 2L);
            final String sql = preparedSql();
            assertTrue(sql.contains(":INSIDE"), sql);
            assertTrue(sql.contains("ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "name LIKE 'tw%\\'", "name GLOB 'tw*\\'", "name LIKE 'tw%' ESCAPE '\\'" })
    void sqlitePatternsInsideACompoundNamedPredicateLeaveTheNextBindingVisible(final String predicate) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = dialect("SQLite");
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.and(Filters.expr(predicate), Filters.eq("id", 2L)))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteQuotedIdentifiersAreNeverRewrittenAsValueExpressions(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        final String where = "id IN (SELECT id AS 'col\\' FROM 'items\\' AS 'path\\' WHERE id = 2)";
        final List<String> columns = List.of("id 'result\\'", "upper(name) 'upper\\'", "2 'num\\'", "'a' 'text\\'");
        try (var query = dao.prepareQuery(columns, Filters.expr(where))) {
            final String sql = preparedSql();
            assertFalse(sql.contains("REPLACE("), sql);
            for (final String name : List.of("RESULT", "UPPER", "NUM", "TEXT", "COL", "ITEMS", "PATH")) {
                assertTrue(sql.contains(name + "\\"), sql);
            }
            assertTrue(sql.contains("WHERE ID = 2"), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteImplicitAliasDoesNotHideNamedParameters(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        try (var query = dao.prepareNamedQuery(List.of("id 'result\\'"), Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertFalse(sql.contains("REPLACE("), sql);
            assertTrue(sql.contains("RESULT\\"), sql);
            assertTrue(sql.endsWith("WHERE ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    // The scanner passes the whole parameter, starting at its marker, as the token before the quoted alias.
    @ParameterizedTest
    @ValueSource(strings = { "?", "?1", ":p", "@p", "$p", "#{p}", ":limit" })
    void sqliteQuotedAliasOfABindParameterStaysAnIdentifier(final String parameter) throws SQLException {
        final LimitDao dao = dialect("SQLite");
        final String where = "id IN (SELECT " + parameter + " 'col\\' FROM items) AND name = 'v\\'";
        try (var query = dao.prepareQuery(List.of("id"), Filters.expr(where))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("[COL\\]") || sql.contains("[col\\]"), sql);
            // The value next to an operator is still rewritten.
            assertEquals(1, Strings.countMatches(sql, "REPLACE("), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void backslashesInSqliteValuesDoNotProduceDeepExpressionTrees(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        final String value = "\\".repeat(1_201);
        try (var query = dao.prepareNamedQuery(List.of("'" + value + "' AS note", "id"), Filters.eq("id", 2L))) {
            // A concatenation per backslash exceeds SQLite's expression depth limit.
            final String sql = preparedSql();
            assertFalse(sql.contains("||"), "The expression depth must be independent of the value length");
            assertTrue(sql.endsWith("WHERE ID = ?"));
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteNamedSubQueryRetainsItsLineBoundaryAndParameters(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        // ParsedSql rejects ambiguous lone-CR '--' comments in raw SubQuery SQL, so verify SQLite's lone-CR
        // line-comment boundary in a structured SubQuery and raw SubQuery rewrite/immutability with SQLite escapes.
        final SubQuery structured = Filters.subQuery("coverage_record", List.of("id"),
                Filters.and(Filters.expr("id>0 --hint\r AND id=4\n"), Filters.le("id", 3L)));
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", structured))) {
            final String sql = preparedSql();
            // SQLite ignores a lone CR until LF. Ending the comment early adds an impossible restriction.
            assertFalse(sql.contains("ID=4"), sql);
            assertTrue(sql.contains("ID <= ?"), sql);
            verify(statement).setLong(1, 3L);
        }

        clearInvocations(connection, statement);
        final String subSql = "SELECT id FROM coverage_record WHERE id<=? AND note = 'a\\'";
        final SubQuery raw = new SubQuery(subSql, List.of(5L));
        try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", raw))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("ID<=?"), sql);
            assertTrue(sql.contains("REPLACE('A\\\\', '\\\\', CHAR(92))"), sql);
            verify(statement).setLong(1, 5L);
        }
        assertEquals(subSql, raw.rawSql());
        assertEquals(List.of(5L), raw.parameters());
    }

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "DuckDB", "CockroachDB", "Oracle", "detected PostgreSQL", "detected Oracle" })
    void mixedQuotingKeepsOnlyTheRealParameterVisible(final String mode) throws SQLException {
        final String product = mode.substring(mode.lastIndexOf(' ') + 1);
        when(database.getDatabaseProductName()).thenReturn(product);
        final LimitDao dao = mode.startsWith("detected") ? create(LimitDao.class) : dialect(product);
        final String alternative = product.equals("Oracle") ? "q'[O'Brien ? :inside]'" : "$tag$O'Brien ? :inside$tag$";
        try (var query = dao.prepareNamedQuery(List.of("'\\' || " + alternative + " AS label", "id"), Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("O''BRIEN ? :INSIDE"), sql);
            assertTrue(sql.endsWith("WHERE ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @Test
    void normalizedProjectionKeepsItsOriginalOrderWhenIterationOrderVaries() throws SQLException {
        final LimitDao dao = dialect("PostgreSQL");
        final var projection = new AbstractCollection<String>() {
            private final List<String> columns = List.of("$tag$text$tag$ AS label", "id");
            private int iterations;

            @Override
            public Iterator<String> iterator() {
                return (iterations++ % 2 == 0 ? columns : columns.reversed()).iterator();
            }

            @Override
            public int size() {
                return columns.size();
            }
        };
        try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("'TEXT' AS LABEL, ID AS \"ID\" FROM"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void postgresNamedBindingsIgnoreTaggedLiteralBodies(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
        final LimitDao dao = configured ? dialect("PostgreSQL") : create(LimitDao.class);
        final String text = "$Tag$a ' ? :id  /* note */ $$ $tag$ b$Tag$";
        try (var query = dao.prepareNamedQuery(List.of(text + " AS label", "id"), Filters.eq("id", 2L))) {
            final String sql = preparedSql();
            assertTrue(sql.contains("'A '' ? :ID /* NOTE */ $$ $TAG$ B' AS LABEL"), sql);
            assertTrue(sql.endsWith("WHERE ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "$tag$", "$x((part)", ":x((part)", "@tag((part)" })
    void sqliteParameterNamesDoNotConcealTheOuterOrdering(final String name) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        assertEquals(0, dao.count(Filters.expr("id = " + name + " AND score = 3 ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID = " + name.toUpperCase(Locale.ROOT) + " AND SCORE = 3"), sql);
    }

    @Test
    void sqliteQuotedParameterNamesDoNotMisparseQuotedOrOuterOrdering() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        // Pair two SQLite parameters containing apostrophes around a quoted 'ORDER BY score' literal so the
        // dialect-neutral builder sees balanced quotes while a non-SQLite scanner would misread the ORDER BY clauses.
        assertEquals(0, dao.count(Filters.expr("id = $x(o'neil) AND name = 'ORDER BY score' AND score = @tag(ns's) ORDER BY id")));
        final String sql = preparedSql().toUpperCase(Locale.ROOT);
        assertTrue(sql.endsWith("WHERE ID = $X(O'NEIL) AND NAME = 'ORDER BY SCORE' AND SCORE = @TAG(NS'S)"), sql);
    }

    @Test
    void anUnusedProjectionStreamDoesNotAcquireAMetadataConnection() throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        final var columns = new java.util.ArrayList<>(List.of("1 // note"));
        final var condition = Filters.expr("id = 200");
        dao.stream(columns, condition).close();
        try (var rows = dao.stream(columns, condition, row -> row.getInt(1))) {
            verify(source, never()).getConnection();
            columns.set(0, "id");
            assertThrows(IllegalArgumentException.class, rows::toList);
        }
        verify(database).getDatabaseProductName();
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "unique", "byId", "get", "list", "query", "first", "page", "prepared", "named" })
    void projectionCommentsAreRejectedBeforePreparation(final String operation) throws SQLException {
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        final var condition = Filters.expr("id = 200 ORDER BY id");
        final String expression = "1 // note";
        final var names = List.of("id", expression);
        assertThrows(IllegalArgumentException.class, () -> {
            switch (operation) {
                case "scalar" -> dao.queryForInt(expression, condition);
                case "unique" -> dao.queryForUniqueValue(expression, condition, Integer.class);
                case "byId" -> dao.queryForInt(expression, 1L);
                case "get" -> dao.getOrNull(1L, names);
                case "list" -> dao.list(names, condition);
                case "query" -> dao.query(names, condition);
                case "first" -> dao.findFirst(names, condition);
                case "page" -> dao.paginate(names, condition, 3, (q, previous) -> {
                }).close();
                case "prepared" -> dao.prepareQuery(names, condition).close();
                case "named" -> dao.prepareNamedQuery(names, condition).close();
                default -> throw new AssertionError(operation);
            }
        });
        verify(connection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void lazyDialectCheckStillValidatesTheProjectionAtStreamCreation() throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        final Condition predicate = Filters.expr("id > 0 // note\n AND id = 2");
        assertThrows(IllegalArgumentException.class, () -> dao.stream(List.of("id", "  "), predicate));
        verify(source, times(0)).getConnection();
    }

    @ParameterizedTest
    @ValueSource(strings = { "id > 0 // note\n AND id < 3", "id > 0 /* outer /* inner */ */", "id > 0 -- note\n AND id = 1\r\n AND id <> 2" })
    void closingUnusedStreamNeverOpensAMetadataConnection(final String predicate) throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        dao.stream(Filters.expr(predicate)).close();
        verify(source, times(0)).getConnection();
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB" })
    void defaultBuilderPreservesConsecutiveMinusOperatorsAndTheOuterOrder(final String product) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn(product);
        final LimitDao dao = create(LimitDao.class);
        final String sql = "id--score > 0 AND score--1 > 2 AND name = '--x' # LIMIT 8\n ORDER BY id DESC";
        assertTrue(dao.findFirst(Filters.expr(sql)).isEmpty());
        final String prepared = preparedSql();
        assertTrue(prepared.endsWith("WHERE ID- -SCORE > 0 AND SCORE- -1 > 2 AND NAME = '--X' ORDER BY ID DESC LIMIT 1"), prepared);
    }

    @Test
    void defaultBuilderStripsOnlyTheRealOrderWhenCountingOnMySql() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("MySQL");
        final LimitDao dao = create(LimitDao.class);
        assertEquals(0, dao.count(Filters.expr("id--score > 1 # ORDER BY id\n AND score > 2 ORDER BY id")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID- -SCORE > 1 AND SCORE > 2"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "##", "#>", "#>>", "#-", "#{}", "#{ }" })
    void configuredMySqlHashCommentsEndBeforeTheNextPredicate(final String marker) throws SQLException {
        final LimitDao dao = dialect("MySQL");
        assertTrue(dao.list(Filters.expr("id > 0 " + marker + " note\n AND id = 2")).isEmpty());
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 AND ID = 2"), sql);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sqliteIgnoresTheEntireLineUpToTheLineFeed(final boolean configured) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("SQLite");
        final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
        assertTrue(dao.list(Filters.expr("id > 0 -- note\r OR id = 3\n AND id = 2")).isEmpty());
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID > 0 AND ID = 2"), sql);
    }

    private static Stream<Arguments> lineFeedComments() {
        return Stream.of("MySQL", "MariaDB", "CockroachDB")
                .flatMap(product -> Stream.of(false, true)
                        .flatMap(configured -> ("CockroachDB".equals(product) ? Stream.of("--") : Stream.of("--", "#"))
                                .map(marker -> Arguments.of(product, configured, marker))));
    }

    @ParameterizedTest
    @MethodSource("lineFeedComments")
    void updateKeepsTheSameAssignmentAndRowsWhenCommentsContainCarriageReturns(final String product, final boolean configured, final String marker)
            throws SQLException {
        when(database.getDatabaseProductName()).thenReturn(product);
        final var dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build();
        final var dao = configured ? JdbcUtil.createDao(DaoImplReadOperationsTestSupport.RecordDao.class, source, dialect)
                : create(DaoImplReadOperationsTestSupport.RecordDao.class);
        final var value = Filters.expr("score " + marker + " note\r + 999\n + 3");
        final var where = Filters.expr("id > 0 " + marker + " note\r OR id = 3\n AND id = 2");
        dao.update("score", value, where);
        final String sql = preparedSql();
        assertTrue(sql.endsWith("SET SCORE = SCORE + 3 WHERE ID > 0 AND ID = 2"), sql);
    }

    @Test
    void invalidConditionAccessorsCannotReachStatementPreparation() throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final var invalid = new SqlExpression("id > 0") {
            @Override
            public Operator operator() {
                return Operator.ON;
            }
        };
        final var cycle = new Where(Filters.eq("id", 1L)) {
            @Override
            public Condition condition() {
                return this;
            }
        };
        for (final Condition predicate : List.of(invalid, cycle)) {
            assertThrows(IllegalArgumentException.class, () -> dao.count(predicate));
            assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate).close());
            assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate));
        }
        assertThrows(IllegalArgumentException.class, () -> dao.update("score", invalid, Filters.eq("id", 1L)));
        verify(source, never()).getConnection();
    }

    @Test
    void invalidArgumentsDoNotAcquireAMetadataConnection() throws SQLException {
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        final Condition predicate = Filters.expr("id > 0 // note\n AND id = 2");
        assertThrows(IllegalArgumentException.class, () -> dao.list(predicate, (Jdbc.RowMapper<Long>) null));
        assertThrows(IllegalArgumentException.class, () -> dao.update(java.util.Map.of(), predicate));
        assertThrows(IllegalArgumentException.class, () -> dao.update(new Record(), List.of(), predicate));
        assertThrows(IllegalArgumentException.class, () -> dao.queryForLong("  ", predicate));
        assertThrows(IllegalArgumentException.class, () -> dao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 2, null));
        verify(source, times(0)).getConnection();
    }

    @Test
    void rejectedAssignmentsNeverAcquireAPooledQueryBuilder() throws SQLException {
        final Dsl dsl = spy(Dsl.PSC);
        final var dao = DaoImpl.createDao(DaoImplReadOperationsTestSupport.RecordDao.class, "coverage_record", source, dsl, null, null, Runnable::run);
        clearInvocations(dsl);

        final Condition second = Filters.eq("id", 2L);
        final Condition invalid = Filters.expr("'wrong' /* unclosed");
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", invalid, second));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", invalid, 2L));
        assertThrows(IllegalArgumentException.class, () -> dao.update(new Record(), List.of("name = 'wrong' // note"), second));
        verify(dsl, never()).update("coverage_record", Record.class);

        dao.update("name", "right", second);
        verify(dsl).update("coverage_record", Record.class);
    }

    @Test
    void emptyAndInvalidBatchesDoNotLookUpAssignmentSyntax() throws SQLException {
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        final List<String> assignment = List.of("name = E'path\\' || '/* x */'");
        assertEquals(0, dao.batchUpdate(List.of(), assignment, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("missing"), 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(new Record()), assignment, 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(java.util.Arrays.asList(new Record(), null), assignment, 1));
        verify(source, times(0)).getConnection();
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "MySQL", "MariaDB", "SQLite", "HSQL Database Engine" })
    void assignmentValuesKeepDialectOperatorsAndCommentBoundaries(final String product) throws SQLException {
        when(database.getDatabaseProductName()).thenReturn(product);
        final var dao = create(DaoImplReadOperationsTestSupport.RecordDao.class);
        final String value = switch (product) {
            case "DuckDB" -> "score // 2";
            case "MySQL", "MariaDB" -> "score--1 ## note\n + 3";
            case "SQLite" -> "score -- note\r + 1\n + 3";
            default -> "score -- note\n + 1\r\n + 3";
        };
        dao.update("score", Filters.expr(value), Filters.eq("id", 2L));
        final String expected = switch (product) {
            case "DuckDB" -> "SCORE // 2";
            case "MySQL", "MariaDB" -> "SCORE- -1 + 3";
            default -> "SCORE + 3";
        };
        final String sql = preparedSql();
        assertTrue(sql.endsWith("SET SCORE = " + expected + " WHERE ID = ?"), sql);
        verify(statement).setLong(1, 2L);
    }

    @ParameterizedTest
    @ValueSource(strings = { "id > 0", "id > 0 // note\n AND id = 2" })
    void emptyStreamReleasesTheStatementBeforeOpeningAFallback(final String predicate) throws SQLException {
        final LimitDao dao = create(LimitDao.class);
        final var result = dao.stream(Filters.expr(predicate), (Jdbc.RowMapper<Long>) rs -> rs.getLong(1)).appendIfEmpty(() -> {
            // A one-connection pool cannot run a fallback query until the first stream releases its connection.
            try {
                verify(rows).close();
                verify(statement).close();
            } catch (final SQLException e) {
                throw new AssertionError(e);
            }
            return com.landawn.abacus.util.stream.Stream.of(42L);
        });
        assertEquals(List.of(42L), result.toList());
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "Snowflake", "detected DuckDB", "detected Snowflake" })
    void countRetainsClauseWordsInsideStandaloneArrays(final String mode) throws SQLException {
        final String product = mode.replace("detected ", "");
        when(database.getDatabaseProductName()).thenReturn(product);
        final LimitDao dao = mode.startsWith("detected") ? create(LimitDao.class) : dialect(product);
        final String predicate = "notes = ['] ORDER BY score ', 'text'] AND id = 3";
        assertEquals(0, dao.count(Filters.expr(predicate + " ORDER BY id DESC")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
    }

    @Test
    void doubleSlashIsAnOperatorOnDuckDb() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("DuckDB");
        final LimitDao dao = create(LimitDao.class);
        assertTrue(dao.findFirst(Filters.expr("id // 2 > 1 ORDER BY id")).isEmpty());
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE ID // 2 > 1 ORDER BY ID LIMIT 1"), sql);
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

    @Test
    void countKeepsKeywordsInATaggedLiteralAndRemovesOnlyTheOuterOrdering() throws SQLException {
        final LimitDao dao = dialect("PostgreSQL");
        assertEquals(0, dao.count(Filters.expr("name = $tag_1$'ORDER BY score' LIMIT 4$tag_1$ ORDER BY id DESC")));
        final String sql = preparedSql();
        assertTrue(sql.endsWith("WHERE NAME = '''ORDER BY SCORE'' LIMIT 4'"), sql);
    }

    private static Stream<Arguments> predicatesContainingClauseTokens() {
        return Stream.of(Arguments.of("MySQL", "name = 'a\\' LIMIT 3'"), Arguments.of("MySQL", "`order\\by` = 0"),
                Arguments.of("H2", "id > 0 // FETCH FIRST 2 ROWS ONLY\rAND score > 1"),
                Arguments.of("Microsoft SQL Server", "[fetch]]next] > 0 AND [offset] > 1"),
                Arguments.of("PostgreSQL", "score::int > 0 AND scores[1:3] = ARRAY[1, 2, 3]"),
                Arguments.of("PostgreSQL", "id > COALESCE((SELECT MAX(k) FROM scores WHERE score > 1), 0)"),
                Arguments.of("PostgreSQL", "name = 'it''s LIMIT 8'"),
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
        // H2's line comment hides ORDER BY from the dialect-neutral clause constructor.
        final var orderOnly = Filters.expr("ORDER // hidden\n BY id");
        return Stream.of(Arguments.of(Filters.limit(2), ""), Arguments.of(Filters.orderBy("id"), ""), Arguments.of(predicate, " WHERE ID > 0"),
                Arguments.of(Filters.where(predicate), " WHERE ID > 0"), Arguments.of(Criteria.builder().where(predicate).build(), " WHERE ID > 0"),
                Arguments.of(orderOnly, ""), Arguments.of(Filters.where(orderOnly), ""), Arguments.of(Criteria.builder().where(orderOnly).build(), ""),
                Arguments.of(Filters.expr("ORDER /* outer /* inner */ */ BY id"), ""), Arguments.of(Filters.expr("score > 20"), " WHERE SCORE > 20"),
                Arguments.of(Filters.where(Filters.expr("id > 0")), " WHERE ID > 0"), Arguments.of(Criteria.builder().where("id > 0").build(), " WHERE ID > 0"),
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
