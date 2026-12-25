package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.ImmutableList;

@Tag("2025")
class DaoProxyDispatchTest {
    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

    @Table(name = "dispatch_item")
    public static final class Item {
        @Id
        public long id;
        public String name;
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
        @Query("SELECT {projection} WHERE {predicate}")
        int prepareQuery(@SqlFragmentList("projection") List<String> projection, @SqlFragment("predicate") Condition predicate) throws SQLException;

        @Query("SELECT {projection} WHERE {predicate}")
        int prepareNamedQuery(@SqlFragmentList("projection") List<String> projection, @SqlFragment("predicate") Condition predicate) throws SQLException;
    }

    public interface ExpressionDao extends CrudDao<Item, Long, ExpressionDao> {
        PreparedQuery prepareQuery(Collection<String> columns, SqlExpression predicate) throws SQLException;

        NamedQuery prepareNamedQuery(Collection<String> columns, SqlExpression predicate) throws SQLException;
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void specializedPrepareOverloadsUseTheSamePredicateSyntax(final boolean named) throws SQLException {
        final JdbcDataSource ds = source();
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            createSchema(statement, 11);
            statement.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
            final ExpressionDao dao = JdbcUtil.createDao(ExpressionDao.class, ds);
            final SqlExpression predicate = Filters.expr("id > 0 // note\n AND id = 2");
            try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(List.of("id"), predicate) : dao.prepareQuery(List.of("id"), predicate)) {
                assertEquals(List.of(2L), query.list(Long.class));
            }
        }
    }

    @DaoConfig(addLimitForSingleQuery = true, callGenerateIdForInsertIfIdNotSet = true, callGenerateIdForInsertWithSqlIfIdNotSet = true)
    public interface RoutedDao extends CrudDao<Item, Long, RoutedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }

        @Override
        default Long generateId() throws SQLException {
            return prepareQuery("SELECT NEXT VALUE FOR dispatch_ids").queryForLong().get();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "id = 1", "id = 1 /* match */", "name <> 'a\\b'", "name <> '$'", "name <> '[x]'", "length(name) = 3",
            "length(name) = 3 AND name <> '@'", "length(name) = 3 AND name <> ':'" })
    void countingWithDialectSensitiveLiteralsResolvesOnlyOneRoute(final String predicate) throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);
        try (Connection conn = first.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one')");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);

            assertEquals(1, dao.count(Filters.expr(predicate)));
            assertEquals(1, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @Test
    void invalidArgumentsFailBeforeConsultingTheRouteForLiteralSyntax() {
        final JdbcDataSource first = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> {
            calls.incrementAndGet();
            return first;
        });
        try {
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);
            final Condition condition = Filters.expr("id = 1 /* match */");
            assertThrows(IllegalArgumentException.class, () -> dao.queryForInt(" ", condition));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(), condition));
            assertThrows(IllegalArgumentException.class, () -> dao.update(new Item(), List.of(), condition));
            assertThrows(IllegalArgumentException.class, () -> dao.queryForInt("id /* projection */", (Condition) null));
            assertEquals(0, calls.get());
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "list", "stream", "count", "update" })
    void customComparisonOperandsAreReadOnlyWhenTheBuilderBindsThem(final String operation) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            final AtomicInteger calls = new AtomicInteger();
            final Condition dynamic = new Binary("id", Operator.EQUAL, 1L) {
                @Override
                public Object propValue() {
                    return (long) calls.incrementAndGet();
                }
            };
            switch (operation) {
                case "list" -> assertEquals(1L, dao.list(dynamic).get(0).id);
                case "stream" -> assertEquals(1L, dao.stream(dynamic).first().get().id);
                case "count" -> assertEquals(1, dao.count(Filters.and(Filters.lt("id", 2L), dynamic)));
                default -> {
                    assertEquals(1, dao.update("name", "changed", dynamic));
                    assertEquals(List.of("changed", "two"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                }
            }
            assertEquals(1, calls.get());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "list", "stream", "update" })
    void dynamicGroupUsesTheSamePredicateForValidationAndExecution(final String operation) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            final AtomicInteger calls = new AtomicInteger();
            final Condition group = new Junction(Operator.OR) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.of(Filters.expr("id > 0 // note\n AND id = " + calls.incrementAndGet()));
                }
            };
            switch (operation) {
                case "list" -> assertEquals(List.of(1L), dao.list(group).stream().map(item -> item.id).toList());
                case "stream" -> assertEquals(List.of(1L), dao.stream(group).map(item -> item.id).toList());
                default -> {
                    assertEquals(1, dao.update("name", "changed", group));
                    assertEquals(List.of("changed", "two"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                }
            }
            assertEquals(1, calls.get());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "where", "junction", "expression", "wrapped" })
    void countEvaluatesUserProvidedPredicatesOnlyOnce(final String type) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one')");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            final AtomicInteger calls = new AtomicInteger();
            final Condition dynamicLiteral = new SqlExpression("id = 1") {
                @Override
                public String literal() {
                    return "id = " + calls.incrementAndGet() + " ORDER BY id LIMIT 1 OFFSET 1";
                }
            };
            final Condition predicate = switch (type) {
                case "where" -> new Where(Filters.eq("id", 1L)) {
                    @Override
                    public Condition condition() {
                        return Filters.eq("id", (long) calls.incrementAndGet());
                    }
                };
                case "junction" -> new Junction(Operator.AND) {
                    @Override
                    public ImmutableList<Condition> conditions() {
                        return ImmutableList.of(Filters.eq("id", (long) calls.incrementAndGet()));
                    }
                };
                case "wrapped" -> Filters.where(dynamicLiteral);
                default -> dynamicLiteral;
            };
            calls.set(0); // The query builder can inspect a literal while constructing a wrapper.
            assertEquals(1, dao.count(predicate));
            assertEquals(1, calls.get());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rawAssignmentsRejectRealH2CommentsButKeepQuotedMarkers(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Item item = new Item();
            item.id = 2;
            final Condition second = Filters.expr("id = 2");

            // When the builder missed the H2 line comment it appended WHERE on the same line.
            // Without a bind variable the database could execute the resulting unfiltered update.
            final List<String> commented = List.of("name = 'wrong' // note");
            assertThrows(IllegalArgumentException.class, () -> dao.update(item, commented, second));
            assertThrows(IllegalArgumentException.class, () -> dao.update(item, commented));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(item), commented, 1));
            assertEquals(List.of("one", "two", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());

            assertEquals(1, dao.update(item, List.of("name = 'a//b'"), second));
            assertEquals("a//b", dao.get(2L).get().name);
            assertEquals(1, dao.update(item, List.of("name = E'path\\' || '/* x */'")));
            assertEquals("path\\/* x */", dao.get(2L).get().name);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void assignmentExpressionsPreserveTextAndTheGeneratedWhereClause(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Condition second = Filters.expr("id = 2");
            final Condition value = Filters.expr("'a' // note\n || 'b'");
            final Map<String, Object> updates = Map.of("name", value);
            assertEquals(1, dao.update(updates, second));
            assertEquals(List.of("one", "ab", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());
            assertEquals(1, dao.update(updates, 2L));
            assertEquals(1, dao.update("name", Filters.expr("'two' /* outer /* inner */ || 'x' */"), second));
            assertEquals("two", dao.get(2L).get().name);
            assertEquals(1, dao.update("name", Filters.expr("E'path\\' || '/* x */'"), 2L));
            assertEquals("path\\/* x */", dao.get(2L).get().name);
            assertThrows(IllegalArgumentException.class, () -> dao.update("name", Filters.expr("'wrong' /* unfinished"), second));
            assertEquals(List.of("one", "path\\/* x */", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "map", "mapById", "raw", "rawById", "batch", "both" })
    void assignmentAndPredicateShareOneRoute(final String action) throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            for (final Statement setup : List.of(firstSetup, secondSetup)) {
                createSchema(setup, 11);
                setup.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
            }
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);
            final Map<String, Object> updates = Map.of("name", Filters.expr("'changed' // note"));
            final List<String> raw = List.of("name = E'path\\' || '/* x */'");
            final Item item = new Item();
            item.id = 2;
            final int updated = switch (action) {
                case "map" -> dao.update(updates, Filters.expr("id = 2"));
                case "mapById" -> dao.update(updates, 2L);
                case "both" -> dao.update(updates, Filters.eq("id", Filters.expr("1 // note\n + 1")));
                case "raw" -> dao.update(item, raw, Filters.eq("id", 2L));
                case "rawById" -> dao.update(item, raw);
                default -> dao.batchUpdate(List.of(item), raw, 1);
            };
            assertEquals(1, updated);
            assertEquals(1, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
            final String expected = action.startsWith("raw") || action.equals("batch") ? "path\\/* x */" : "changed";
            assertEquals(expected, JdbcUtil.prepareQuery(a, "SELECT name FROM dispatch_item WHERE id = 2").queryForString().get());
            assertEquals("two", JdbcUtil.prepareQuery(b, "SELECT name FROM dispatch_item WHERE id = 2").queryForString().get());
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void dollarQuotedValuesAndNamedBindingsRemainIndependent(final boolean configured, final boolean postgresqlMode) throws SQLException {
        final JdbcDataSource source = source();
        if (postgresqlMode) {
            source.setURL(source.getURL() + ";MODE=PostgreSQL");
        }
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + ":" + row.getLong(2);
            final var second = Filters.eq("id", 2L);
            for (final String literal : List.of("? :id", "hi   x", "a ' ? :id", "x/**/y", "x//y", "\\path\\", "\\'a\\\\b", "END ORDER BY id LIMIT 0", "")) {
                final Collection<String> columns = List.of("(SELECT $$" + literal + "$$) AS txt", "id");
                final List<String> expected = List.of(literal + ":2");
                try (var query = dao.prepareNamedQuery(columns, second)) {
                    assertEquals(expected, query.list(mapper), literal);
                }
                try (var rows = dao.stream(columns, second, mapper)) {
                    assertEquals(expected, rows.toList(), literal);
                }
                assertEquals(expected, dao.list(columns, second, mapper), literal);
                assertEquals(literal, dao.queryForString("$$" + literal + "$$", 2L).get(), literal);
                assertEquals(literal, dao.getOrNull(2L, List.of("$$" + literal + "$$ AS name", "ID")).name, literal);
            }
            final var matching = Filters.and(second, Filters.expr("$$a ' ? :id$$ = 'a '' ? :id' AND $$x/**/y$$ = 'x/**/y'"));
            try (var query = dao.prepareNamedQuery(matching)) {
                assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
            }
            assertEquals(1, dao.count(matching));
            assertEquals(1, dao.update("name", Filters.expr("$$a ' ? :id  /* x */$$"), matching));
            assertEquals("a ' ? :id  /* x */", dao.get(2L).get().name);
            assertNull(dao.get(1L).get().name);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2UnicodeEscapesDoNotConcealTheFollowingParameter(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            // H2 joins the parts before it interprets the chosen Unicode escape character.
            for (final String expression : List.of("U&'\\005C' 'x\\' UESCAPE '$'", "U&'A!005C!0061\\' UESCAPE '!'", "U&'!005C\\' UESCAPE '!'",
                    "U&'x\\'' ? :extra' UESCAPE '!'", "U&'a\\' '\\' 'cc' UESCAPE '$'", "U&'\\0061' UESCAPE '\\'", "U&'a\\' '\\'")) {
                final String expected;
                try (var result = stmt.executeQuery("SELECT " + expression)) {
                    assertTrue(result.next());
                    expected = result.getString(1);
                }
                final Collection<String> projection = List.of(expression + " AS txt", "id");
                try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                    assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2TypedLiteralsStayTypedWhenAnotherValueNeedsEscaping(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            for (final String expression : List.of("DATE '2024-' '01-01'", "TIME '09:' '30:00'", "INTERVAL '1' '2' DAY", "X'41' '42' '43'",
                    "U&'a' '\\0062' 'c'")) {
                assertEquals(1, dao.count(Filters.expr(expression + " IS NOT NULL AND length('a\\') = 2")), expression);
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "H2", "PostgreSQL", "Oracle" })
    void keywordsCanTouchTheOpeningQuoteWithoutBecomingLiteralPrefixes(final String product) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build());
            for (final String expression : List.of("CASE WHEN id = 2 THEN'abc\\' ELSE 'no' END", "CASE WHEN id = 1 THEN 'no' ELSE'abc\\' END",
                    "CASE WHEN id = 2 THEN N'abc\\' ELSE 'no' END", "CASE WHEN id = 2 THEN'abc\\\\' ELSE 'no' END")) {
                final String expected;
                try (var rows = stmt.executeQuery("SELECT " + expression + " FROM dispatch_item WHERE id = 2")) {
                    assertTrue(rows.next());
                    expected = rows.getString(1) + "|a   b|2";
                }
                final Collection<String> columns = List.of(expression + " AS label", "'a   b' AS txt", "id");
                try (var query = dao.prepareNamedQuery(columns, Filters.eq("id", 2L))) {
                    assertEquals(List.of(expected), query.list(row -> row.getString(1) + "|" + row.getString(2) + "|" + row.getLong(3)), expression);
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "Oracle" })
    void plainAndAlternativeLiteralsRoundTripWithoutConsumingBindings(final String product) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            // H2 executes the portable SQL rendered by the configured dialect.
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build());
            final String quoted = product.equals("Oracle") ? "q'[O'Brien]'" : "$q$O'Brien$q$";
            final Condition second = Filters.eq("id", 2L);
            for (final String value : List.of("\\", "path\\", "x\\' ? :id", "a\\\\b\\", "x\\''--?")) {
                final String plain = "'" + value.replace("'", "''") + "'";
                for (final String expression : List.of(plain, plain + " || " + quoted, quoted + " || " + plain)) {
                    final String expected = expression.equals(plain) ? value : expression.startsWith(plain) ? value + "O'Brien" : "O'Brien" + value;
                    final Collection<String> projection = List.of(expression + " AS label", "id");
                    try (var query = dao.prepareNamedQuery(projection, second)) {
                        assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                    }
                }
                try (var query = dao.prepareNamedQuery(Filters.and(Filters.expr("length(" + plain + ") > 0"), second))) {
                    assertEquals(List.of(2L), query.list(row -> row.getLong("id")), plain);
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "q", "nq" })
    void oracleQuotedTextAndFollowingBindingsRoundTripThroughPortableSql(final String prefix) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            // Run the rendered expression on H2 so the test also checks the value returned after SQL decoding.
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("Oracle", "19")).build());
            for (final String text : List.of("path\\", "text\\' :extra", "ab\\' ? :id\\", "a\\\\'b", "O'Brien", "a\\' -- text")) {
                final Collection<String> projection = List.of(prefix + "'[" + text + "]' AS label", "id");
                try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                    assertEquals(List.of(text + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), text);
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void adjacentBinaryAndUnicodeH2LiteralsKeepTheirPrefix(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            for (final String expression : List.of("X'41' '42' '43'", "U&'a' 'b' 'c'", "U&'a' '\\0062' 'c'")) {
                // A dollar literal also triggers dialect detection on the unconfigured path.
                final String joined = expression + " || $$end$$";
                final String expected;
                try (var result = stmt.executeQuery("SELECT " + joined)) {
                    assertTrue(result.next());
                    expected = result.getString(1);
                }
                assertEquals(2, dao.count(Filters.expr("length(" + expression + ") = 3")), expression);
                final Collection<String> projection = List.of(joined + " AS txt");
                try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                    assertEquals(List.of(expected), query.list(rs -> rs.getString(1)), expression);
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void adjacentH2LiteralsAreDecodedTogetherAndPreserveStoredValues(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Condition second = Filters.eq("id", 2L);
            for (final String expression : List.of("'a\\' 'b\\\\'", "'hi' 'res\\'", "N'a' 'b\\'", "'z\\''foo' 'bar\\\\'", "E'a\\' '\\b'", "E'\\' '\\'",
                    "'a\\'\n'b\\\\'", "'a\\' /* separator */ 'b\\\\'", "'a\\' // separator\n'b\\\\'", "'x' 'y' 'z\\'")) {
                final String expected;
                try (var result = stmt.executeQuery("SELECT " + expression)) {
                    assertTrue(result.next());
                    expected = result.getString(1);
                }
                // An escape prefix on just the first token changes the meaning of later backslashes.
                assertEquals(1, dao.update(Map.of("name", Filters.expr(expression)), second), expression);
                assertEquals(expected, dao.get(2L).get().name, expression);
                assertNull(dao.get(1L).get().name);
                assertEquals(1, dao.count(Filters.expr("id = 2 AND length(" + expression + ") = " + expected.length() + " ORDER BY id")), expression);
                if (!expression.contains("/*") && !expression.contains("//")) {
                    final Collection<String> projection = List.of(expression + " AS txt");
                    try (var query = dao.prepareNamedQuery(projection, second)) {
                        assertEquals(List.of(expected), query.list(rs -> rs.getString(1)), expression);
                    }
                }
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "H2,false", "H2,true", "SQLite,true" })
    void backslashBeforeAQuoteNeverChangesTheFollowingNamedParameters(final String product, final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            // The SQLite case renders for that dialect and runs its portable expression on H2.
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "3")).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final var filter = Filters.and(Filters.eq("id", 2L), Filters.expr("'\\'':id' LIKE '%:id%'"));
            try (var query = dao.prepareNamedQuery(filter)) {
                assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
            }
            final var id = Filters.eq("id", 2L);
            final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + ":" + row.getLong(2);
            final String longPath = "\\".repeat(1_201);
            assertEquals(longPath, dao.queryForString("'" + longPath + "'", 2L).get());
            for (final String body : List.of("path\\", "\\' :id", "a\\' /* text */", "\\' -- x", "x\\\\", "a\\\\\\'b\\", "p\\''x'", "p\\'\n\nb")) {
                final String literal = "'" + body.replace("'", "''") + "'";
                final Collection<String> projection = List.of(literal + " || 'a   b' AS txt", "id");
                final List<String> expected = List.of(body + "a   b:2");
                try (var query = dao.prepareNamedQuery(projection, id)) {
                    assertEquals(expected, query.list(mapper), body);
                }
                try (var rows = dao.stream(projection, id, mapper)) {
                    assertEquals(expected, rows.toList(), body);
                }
                assertEquals(body, dao.queryForString(literal, 2L).get(), body);
                assertEquals(1, dao.update("name", Filters.expr(literal), filter), body);
                assertEquals(body, dao.get(2L).get().name);
                assertNull(dao.get(1L).get().name);
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void namedSubQueriesDoNotRetokenizeDollarQuotedText(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final String sql = "SELECT id FROM dispatch_item WHERE $$hi   x$$ = 'hi   x' AND id = ?";
            final SubQuery raw = new SubQuery(sql, List.of(2L));
            final Condition cond = Filters.in("id", raw);
            try (var query = dao.prepareNamedQuery(cond)) {
                assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
            }
            try (var query = dao.prepareQuery(cond)) {
                assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
            }
            assertEquals(sql, raw.rawSql());
            assertEquals(List.of(2L), raw.parameters());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2DollarQuotesAndEscapeStringsProtectLiteralText(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            for (final String space : List.of("\u3000", "\u00a0")) {
                final Condition predicate = Filters.expr("id > 0 AND 'a b' =" + space + "$$a/* outer /* inner */ */b$$");
                assertEquals(0, dao.count(predicate));
                assertEquals(0, dao.delete(predicate));
            }
            // H2 tokenizes E strings like ordinary SQL strings. The next literal must retain
            // comment characters and runs of spaces even after an odd number of backslashes.
            final Condition path = Filters.expr("id > 0 AND LENGTH(E'path\\' || '/* x */') <> 12");
            assertEquals(0, dao.delete(path));
            assertEquals(0, dao.count(path));
            final Condition spaces = Filters.expr("id > 0 AND LENGTH(e'a\\''b' || 'a    b') = 10");
            assertEquals(2, dao.list(spaces).size());
            assertEquals(2, dao.stream(spaces).count());
            assertEquals(2, dao.count(Filters.expr("id > 0")));
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void expressionInsideAnAssignmentCannotHideTheGeneratedPredicate(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Condition second = Filters.expr("id = 2");
            final Condition value = Filters.gt("id", Filters.expr("1 // note\n + 1"));
            assertEquals(1, dao.update("name", value, second));
            assertEquals(List.of("one", "FALSE", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
            assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.gt("id", Filters.expr("1 /* incomplete"))));
            assertEquals(3, dao.count(Filters.expr("id > 0")));
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void columnExpressionsMustNotHideTheRightSideOfAPredicate(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final String commented = "id // note\n + 1";

            // H2 accepts a nonzero number as a predicate. Losing the rest of the column
            // expression in the builder would turn this comparison into WHERE id.
            assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.eq(commented, Filters.expr("3"))));
            assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.between(commented, 3, 4)));
            assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.in(commented, List.of(3, 4))));
            assertThrows(IllegalArgumentException.class, () -> dao.update("name = 'other' // note", Filters.expr("'x'"), Filters.expr("id = 1")));
            assertEquals(3, dao.count(Filters.eq("LENGTH('a//b')", 4)));
            assertEquals(List.of("one", "two", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void groupedQueriesKeepTheCompleteHavingPredicate(final boolean configured) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
            final ItemDao dao = configured
                    ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, source);
            final Condition cond = Criteria.builder()
                    .where("id > 0")
                    .groupBy("id")
                    .having("id > 0 /* outer /* inner */ AND id = 4 */ AND id = 2")
                    .orderBy("id")
                    .build();
            assertEquals(List.of(2L), dao.list(List.of("id"), cond).stream().map(row -> row.id).toList());
            assertEquals(1, dao.count(cond));
            assertEquals(2L, dao.findFirst(List.of("id"), cond).get().id);
            assertEquals(List.of(2L), dao.stream(List.of("id"), cond).map(row -> row.id).toList());
            try (var pages = dao.paginate(List.of("id"), cond, 1, (q, previous) -> {
            }, (Jdbc.ResultExtractor<Long>) rs -> rs.next() ? rs.getLong(1) : null)) {
                assertEquals(2L, pages.first().get());
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "and", "or", "where", "criteria", "bound", "negated", "quoted", "twoLiterals", "binary", "between", "notBetween", "in", "notIn",
            "binaryIn", "rows", "notRows", "scalar", "subQuery", "notSubQuery", "any", "some", "all", "exists", "notExists", "raw" })
    void compositePredicatesKeepTheirLiteralsAndBoundValues(final String form) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            final Condition literal = Filters.expr("id > 0 // note\n AND id = 2");
            final SubQuery sub = new SubQuery("dispatch_item", "id", Filters.and(literal, Filters.lt("id", 3L)));
            final Condition cond = switch (form) {
                case "and" -> Filters.and(literal);
                case "or" -> Filters.or(literal);
                case "where" -> Filters.where(Filters.and(literal));
                case "criteria" -> Criteria.builder().where(Filters.or(literal)).build();
                case "bound" -> Filters.and(Filters.gt("id", 1L), Filters.or(literal, Filters.eq("id", 9L)));
                case "quoted" -> Filters.and(Filters.eq("id", 2L), Filters.not(Filters.expr("name = 'a//b'")));
                case "twoLiterals" -> Filters.and(Filters.expr("id > 0 // note\n AND id > 1"), Filters.expr("id < 4 // note\n AND id < 3"));
                case "binary" -> Filters.eq("id", Filters.expr("1 // note\n + 1"));
                case "between" -> Filters.between("id", Filters.expr("1 // note\n + 1"), 2L);
                case "notBetween" -> Filters.notBetween("id", 0L, Filters.expr("0 // note\n + 1")).and(Filters.lt("id", 3L));
                case "in" -> Filters.in("id", List.of(4L, Filters.expr("1 // note\n + 1"), 5L));
                case "notIn" -> Filters.notIn("id", List.of(1L, Filters.expr("2 // note\n + 1")));
                case "binaryIn" -> Filters.binary("id", Operator.IN, List.of(4L, Filters.expr("1 // note\n + 1"), 5L));
                case "rows" -> new In(List.of("id", "name"), List.of(List.of(4L, "four"), List.of(Filters.expr("1 // note\n + 1"), Filters.expr("name"))));
                case "notRows" -> new NotIn(List.of("id", "name"), List.of(List.of(1L, "one"), List.of(Filters.expr("2 // note\n + 1"), "three")));
                case "scalar" -> Filters.eq("id", new SubQuery(Item.class, "id", literal));
                case "subQuery" -> Filters.in("id", sub);
                case "notSubQuery" -> Filters.notIn("id", new SubQuery("dispatch_item", "id", Filters.not(literal)));
                case "any" -> Filters.eq("id", Filters.any(sub));
                case "some" -> Filters.eq("id", Filters.some(sub));
                case "all" -> Filters.eq("id", Filters.all(sub));
                case "exists" -> Filters.and(Filters.exists(sub), Filters.eq("id", 2L));
                case "notExists" -> Filters.and(Filters.notExists(new SubQuery("dispatch_item", "id", Filters.and(literal, Filters.eq("id", 4L)))),
                        Filters.eq("id", 2L));
                case "raw" -> Filters.in("id", new SubQuery("SELECT id FROM dispatch_item WHERE id > 0 // note\n AND id = ?", List.of(2L)));
                default -> Filters.not(Filters.expr("id > 0 /* outer /* inner */ AND id=1 */ AND id <> 2"));
            };
            final String originalSql = cond.toString();
            final List<?> bindings = cond.parameters();
            assertEquals(1, dao.update(Map.of("name", "changed"), cond));
            assertEquals(List.of("one", "changed", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
            assertEquals(1, dao.count(cond));
            assertEquals(List.of(2L), dao.stream(cond).map(item -> item.id).toList());
            assertEquals(1, dao.delete(cond));
            assertEquals(List.of(1L, 3L), dao.list(Filters.orderBy("id")).stream().map(item -> item.id).toList());
            assertEquals(originalSql, cond.toString());
            assertEquals(bindings, cond.parameters());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void annotatedOverloadsUseTheirOwnSql(final boolean named) throws SQLException {
        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source());
        final List<String> projection = List.of("42");
        final Condition predicate = Filters.expr("1 = 1");

        // A built-in projection would need the entity table. Neither custom SQL statement needs it.
        assertEquals(42, named ? dao.prepareNamedQuery(projection, predicate) : dao.prepareQuery(projection, predicate));
    }

    @Tag("integration")
    @Test
    void invalidArgumentsAreRejectedBeforeLookingUpTheDialect() throws SQLException {
        final JdbcDataSource db = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> {
            calls.incrementAndGet();
            return db;
        });
        try {
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, db);
            calls.set(0);
            final Condition ambiguous = Filters.expr("id > 0 // comment\n AND id = 2");
            assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("id // comment"), (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> dao.queryForString(" ", ambiguous));
            assertThrows(IllegalArgumentException.class, () -> dao.queryForSingleValue("name", ambiguous, (Class<String>) null));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(), ambiguous));
            assertThrows(IllegalArgumentException.class, () -> dao.update((Map<String, Object>) null, ambiguous));
            assertThrows(IllegalArgumentException.class, () -> dao.update(new Item(), List.of(), ambiguous));
            assertEquals(0, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @Test
    void positionalInsertFailsBeforeLookingUpTheRouteOrGeneratingIds() throws SQLException {
        final JdbcDataSource source = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> {
            calls.incrementAndGet();
            return source;
        });

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            createSchema(statement, 11);
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, source);
            calls.set(0);
            final Item item = new Item();
            assertThrows(IllegalArgumentException.class, () -> dao.insert("INSERT INTO dispatch_item (id) VALUES (?)", item));
            assertEquals(0, calls.get());
            assertEquals(0, item.id);
            assertEquals(11L, dao.generateId(), "An invalid statement must not consume an ID");
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void idGeneratorsAndTheirInsertShareOneRoute(final boolean batch) throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            createSchema(firstSetup, 11);
            createSchema(secondSetup, 101);
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);
            final Item item = new Item();

            if (batch) {
                assertEquals(List.of(11L, 12L), dao.batchInsert(List.of(item, new Item()), 1));
            } else {
                assertEquals(11L, dao.insert(item));
            }

            assertEquals(11L, item.id);
            assertEquals(1, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
            assertEquals(101L, dao.generateId(), "The next invocation resolves its own route");
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @Test
    void allPagesUseTheRouteOfTheFirstStatement() throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            createSchema(firstSetup, 11);
            createSchema(secondSetup, 101);
            firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);
            final Jdbc.ResultExtractor<List<Long>> ids = rs -> rs.next() ? List.of(rs.getLong(1)) : List.of();
            try (var pages = dao.paginate(List.of("id"), Filters.expr("id > ? ORDER BY id"), 1,
                    (query, previous) -> query.setLong(1, previous == null ? 0 : previous.get(0)), ids)) {
                assertEquals(0, calls.get(), "The stream must select its first route lazily");
                assertEquals(List.of(List.of(1L), List.of(2L)), pages.toList());
                assertEquals(1, calls.get(), "The final empty page must use the same route, too");
            }
            assertNull(DaoUtil.pinnedDataSource(dao));
            assertEquals(101L, dao.generateId());
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "E'O\\'Brien'", "e'O\\'Brien'", "q'[O'Brien]'", "NQ'!O'Brien!'" })
    void paginationRecognizesTheOuterOrderByAfterAnEscapedLiteral(final String literal) throws SQLException {
        final String product = literal.startsWith("E") || literal.startsWith("e") ? "PostgreSQL" : "Oracle";
        final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "19")).build();
        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source(), dialect);

        // The target dialect validates ordering when constructing the stream. Avoid executing
        // vendor-specific literal syntax against H2.
        try (var pages = dao.paginate(Filters.expr("name <> " + literal + " ORDER BY id"), 2, (query, previous) -> {
        })) {
            assertNotNull(pages);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "count", "pinnedCount", "quotedCount", "quotedFirst", "findFirst", "paginate", "pinned" })
    void readsKeepTheSourceUsedForDialectDetectionOrAnEnclosingScope(final String operation) throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        final boolean pinned = operation.startsWith("pinned");
        ROUTE.set(() -> calls.getAndIncrement() == 0 && !pinned ? first : second);

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            createSchema(firstSetup, 11);
            createSchema(secondSetup, 101);
            firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);

            // The default dialect checks the database metadata for actual nested block comments.
            final Condition cond = Filters.expr("id > 0 /* outer /* inner */ AND id=3 */ ORDER BY id");
            switch (operation) {
                case "count" -> assertEquals(2, dao.count(cond));
                case "pinnedCount" -> assertEquals(2, DaoUtil.withPinnedDataSource(dao, first, () -> dao.count(cond)).intValue());
                case "quotedCount" -> assertEquals(2, dao.count(Filters.expr("id > 0 AND 'path\\' IS NOT NULL ORDER BY id")));
                case "quotedFirst" -> assertEquals(1L, dao.findFirst(Filters.expr("id > 0 AND E'path\\' IS NOT NULL ORDER BY id")).get().id);
                case "findFirst" -> assertEquals(1, dao.findFirst(cond).get().id);
                default -> {
                    final Jdbc.ResultExtractor<Long> firstId = rs -> rs.next() ? rs.getLong(1) : null;
                    try (var pages = pinned ? DaoUtil.withPinnedDataSource(dao, first, () -> dao.paginate(Filters.expr("id > 0 ORDER BY id"), 1, (q, prev) -> {
                    }, firstId)) : dao.paginate(cond, 1, (q, prev) -> {
                    }, firstId)) {
                        assertNull(DaoUtil.pinnedDataSource(dao));
                        assertEquals(1L, pages.first().get());
                    }
                }
            }
            assertEquals(pinned ? 0 : 1, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "list", "stream", "prepare", "named", "update", "delete", "column", "streamColumn", "idColumn", "pageColumn" })
    void dialectSpecificCommentsUseOneRouteForOrdinaryReadsAndWrites(final String operation) throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            createSchema(firstSetup, 11);
            createSchema(secondSetup, 101);
            firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);

            final Condition cond = Filters.expr("id > 0 /* outer /* inner */ AND id=1 */ AND id=2");
            final String column = "E'path\\' || id";
            switch (operation) {
                case "column" -> assertEquals("path\\2", dao.queryForString(column, Filters.eq("id", 2L)).get());
                case "idColumn" -> assertEquals("path\\2", dao.queryForString(column, 2L).get());
                case "streamColumn" -> {
                    try (var rows = dao.stream(List.of(column), Filters.eq("id", 2L), rs -> rs.getString(1))) {
                        assertEquals(0, calls.get());
                        assertEquals(List.of("path\\2"), rows.toList());
                    }
                }
                case "pageColumn" -> {
                    final Jdbc.ResultExtractor<String> text = rs -> rs.next() ? rs.getString(1) : null;
                    try (var pages = dao.paginate(List.of(column), Filters.expr("id = 2 ORDER BY id"), 2, (q, previous) -> {
                    }, text)) {
                        assertEquals("path\\2", pages.first().get());
                    }
                }
                case "list" -> assertEquals(2, dao.list(Filters.where(cond)).get(0).id);
                case "stream" -> {
                    try (var rows = dao.stream(cond)) {
                        assertNull(DaoUtil.pinnedDataSource(dao));
                        assertEquals(2, rows.first().get().id);
                    }
                }
                case "prepare" -> {
                    try (PreparedQuery query = dao.prepareQuery(List.of("id"), cond)) {
                        assertEquals(List.of(2L), query.list(Long.class));
                    }
                }
                case "named" -> {
                    try (NamedQuery query = dao.prepareNamedQuery(List.of("id"), cond)) {
                        assertEquals(List.of(2L), query.list(Long.class));
                    }
                }
                case "update" -> assertEquals(1, dao.update(Map.of("name", "two"), cond));
                default -> assertEquals(1, dao.delete(cond));
            }
            assertEquals(1, calls.get());
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void preparedQueriesPreserveTheConditionAfterASlashComment(final boolean configured) throws SQLException {
        final JdbcDataSource ds = source();
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
            final ItemDao dao = configured ? JdbcUtil.createDao(ItemDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                    : JdbcUtil.createDao(ItemDao.class, ds);
            final Condition cond = Filters.expr("id > 0 // comment\n AND id = 2");
            try (PreparedQuery query = dao.prepareQuery(cond);
                 NamedQuery named = dao.prepareNamedQuery(cond)) {
                assertEquals(List.of(2L), query.list(Item.class).stream().map(item -> item.id).toList());
                assertEquals(List.of(2L), named.list(Item.class).stream().map(item -> item.id).toList());
            }
        }
    }

    @Tag("integration")
    @Test
    void lazyStreamUsesAnEnclosingRouteAndOtherwiseResolvesOnFirstRead() throws SQLException {
        final JdbcDataSource first = source();
        final JdbcDataSource second = source();
        final AtomicInteger calls = new AtomicInteger();
        ROUTE.set(() -> {
            calls.incrementAndGet();
            return second;
        });

        try (Connection a = first.getConnection();
             Connection b = second.getConnection();
             Statement firstSetup = a.createStatement();
             Statement secondSetup = b.createStatement()) {
            createSchema(firstSetup, 11);
            createSchema(secondSetup, 101);
            firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1)");
            secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (2)");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            calls.set(0);
            final Condition cond = Filters.expr("id > 0");
            for (final String sql : List.of("id > 0", "id > 0 // note\n AND id = 2", "id > 0 /* outer /* inner */ */", "id > 0 /* a */ /* b */",
                    "'--\nX\r\n' = '--\nY\r\n'", "id > 0 -- a\r\n AND id > 0\r\n")) {
                dao.stream(Filters.expr(sql)).close();
                assertEquals(0, calls.get(), "A closed, unused stream must leave the route unresolved for " + sql);
            }
            final var projection = new java.util.ArrayList<>(List.of("id"));
            final Condition filtered = Filters.expr("id > 0 // note\n AND id < 3");
            try (var rows = DaoUtil.withPinnedDataSource(dao, first, () -> dao.stream(cond));
                 var pinned = DaoUtil.withPinnedDataSource(dao, first, () -> dao.stream(projection, filtered));
                 var other = dao.stream(List.of("id"), filtered, (Jdbc.RowMapper<Long>) rs -> rs.getLong(1))) {
                projection.set(0, "name");
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(0, calls.get());
                assertEquals(1, rows.first().get().id);
                assertEquals(1, pinned.first().get().id, "A deferred query uses the projection and route selected at creation");
                assertEquals(0, calls.get());
                assertEquals(2L, other.first().get());
                assertEquals(1, calls.get());
            }
        } finally {
            ROUTE.remove();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "\n", "\r\n", "\r" })
    void h2SlashCommentCannotHideTheWritePredicate(final String end) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            final Condition cond = Filters.expr("id > 0 // note" + end + " AND id = 2");
            assertEquals(1, dao.update(Map.of("name", "changed"), cond));
            assertEquals(List.of("one", "changed", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
            assertEquals(1, dao.delete(cond));
            assertEquals(List.of(1L, 3L), dao.list(Filters.orderBy("id")).stream().map(item -> item.id).toList());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "id > 0 /* unclosed", "id > 0 /* outer /* inner */ AND id = 2" })
    void h2RejectsUnterminatedBlockCommentsBeforeWrites(final String predicate) throws SQLException {
        final JdbcDataSource source = source();
        try (Connection conn = source.getConnection();
             Statement stmt = conn.createStatement()) {
            createSchema(stmt, 11);
            stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.expr(predicate)));
            assertEquals(2, dao.count(Filters.expr("id > 0")));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = { "MySQL|name <> $price$", "SQLite|id IN (SELECT e'path\\' FROM t)",
            "PostgreSQL|name <> $\u2603$O'Brien$\u2603$" })
    void paginationUsesTheConfiguredIdentifierAndStringDelimiters(final String product, final String predicate) throws SQLException {
        final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "1")).build();
        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source(), dialect);
        try (var pages = dao.paginate(Filters.expr(predicate + " ORDER BY id"), 2, (query, previous) -> {
        })) {
            assertNotNull(pages);
        }
    }

    private static JdbcDataSource source() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:dispatch_" + UUID.randomUUID());
        return source;
    }

    private static void createSchema(final Statement statement, final int firstId) throws SQLException {
        statement.execute("CREATE TABLE dispatch_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
        statement.execute("CREATE SEQUENCE dispatch_ids START WITH " + firstId);
    }
}
