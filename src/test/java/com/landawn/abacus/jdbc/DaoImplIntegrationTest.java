package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;
import com.landawn.abacus.util.stream.Stream;

import lombok.Getter;
import lombok.Setter;

/**
 * End-to-end integration coverage for the dynamically generated DAO implementation
 * ({@link DaoImpl}) backed by a real in-memory H2 database. Exercising a live
 * {@link CrudDao} drives the generated CRUD method bodies plus the underlying
 * {@link JdbcUtil} / {@code AbstractQuery} execution paths that mock-only unit tests
 * cannot reach.
 */
@Tag("integration")
@TestInstance(Lifecycle.PER_CLASS)
public class DaoImplIntegrationTest extends TestBase {

    @Test
    public void testBatchOperationsRejectNullEntitiesButRetainNullScalarIds() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(Arrays.asList((UserAccount) null)));
        assertThrows(IllegalArgumentException.class, () -> dao.batchDelete(Arrays.asList((UserAccount) null)));
        assertEquals(0, dao.batchDeleteByIds(Arrays.asList((Long) null)));
    }

    @Table("user_account")
    public static class UserAccount {
        @Id
        @ReadOnly
        private Long id;
        private String firstName;
        private String lastName;
        private int age;
        private boolean active;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getLastName() {
            return lastName;
        }

        public void setLastName(final String lastName) {
            this.lastName = lastName;
        }

        public int getAge() {
            return age;
        }

        public void setAge(final int age) {
            this.age = age;
        }

        public boolean isActive() {
            return active;
        }

        public void setActive(final boolean active) {
            this.active = active;
        }
    }

    public interface UserAccountDao extends CrudDao<UserAccount, Long, UserAccountDao> {
    }

    public interface UniquePrimitiveDao extends CrudDao<UserAccount, Long, UniquePrimitiveDao> {
        @Query(value = "SELECT age FROM user_account", op = QueryOperation.queryForUnique)
        u.OptionalBoolean booleanValue() throws SQLException;

        @Query(value = "SELECT age FROM user_account", op = QueryOperation.findOnlyOne)
        u.OptionalChar charValue() throws SQLException;

        @Query("SELECT age FROM user_account")
        u.OptionalByte queryForUniqueByte() throws SQLException;

        @Query("SELECT age FROM user_account")
        u.OptionalShort findOnlyOneShort() throws SQLException;

        @Query(value = "SELECT age FROM user_account", op = QueryOperation.queryForUnique)
        u.OptionalInt intValue() throws SQLException;

        @Query(value = "SELECT age FROM user_account", op = QueryOperation.findOnlyOne)
        u.OptionalLong longValue() throws SQLException;

        @Query("SELECT age FROM user_account")
        u.OptionalFloat queryForUniqueFloat() throws SQLException;

        @Query("SELECT age FROM user_account")
        u.OptionalDouble findOnlyOneDouble() throws SQLException;

        @Query(value = "SELECT age FROM user_account ORDER BY id", op = QueryOperation.queryForSingle)
        u.OptionalInt queryForUniqueFirstRow() throws SQLException;
    }

    public interface FirstPrimitiveDao extends CrudDao<UserAccount, Long, FirstPrimitiveDao> {
        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalBoolean booleanValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalChar charValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalByte byteValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalShort shortValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalInt intValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalLong longValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalFloat floatValue() throws SQLException;

        @Query("SELECT age FROM user_account ORDER BY id")
        u.OptionalDouble doubleValue() throws SQLException;

        @Query(value = "SELECT age FROM user_account", op = QueryOperation.queryForUnique)
        int uniqueValue() throws SQLException;
    }

    @Test
    public void testUniquePrimitiveOptionalsPreserveEmptyNullAndDuplicateSemantics() throws SQLException {
        final UniquePrimitiveDao uniqueDao = JdbcUtil.createDao(UniquePrimitiveDao.class, ds);
        final FirstPrimitiveDao firstDao = JdbcUtil.createDao(FirstPrimitiveDao.class, ds);
        final List<Throwables.Supplier<?, SQLException>> queries = List.of(uniqueDao::booleanValue, uniqueDao::charValue, uniqueDao::queryForUniqueByte,
                uniqueDao::findOnlyOneShort, uniqueDao::intValue, uniqueDao::longValue, uniqueDao::queryForUniqueFloat, uniqueDao::findOnlyOneDouble);
        final List<Throwables.Supplier<?, SQLException>> firstQueries = List.of(firstDao::booleanValue, firstDao::charValue, firstDao::byteValue,
                firstDao::shortValue, firstDao::intValue, firstDao::longValue, firstDao::floatValue, firstDao::doubleValue);
        final List<Object> emptyValues = List.of(u.OptionalBoolean.empty(), u.OptionalChar.empty(), u.OptionalByte.empty(), u.OptionalShort.empty(),
                u.OptionalInt.empty(), u.OptionalLong.empty(), u.OptionalFloat.empty(), u.OptionalDouble.empty());
        final List<Object> nullValues = List.of(u.OptionalBoolean.of(false), u.OptionalChar.of((char) 0), u.OptionalByte.of((byte) 0),
                u.OptionalShort.of((short) 0), u.OptionalInt.of(0), u.OptionalLong.of(0), u.OptionalFloat.of(0), u.OptionalDouble.of(0));
        final List<Object> oneValues = List.of(u.OptionalBoolean.of(true), u.OptionalChar.of('1'), u.OptionalByte.of((byte) 1), u.OptionalShort.of((short) 1),
                u.OptionalInt.of(1), u.OptionalLong.of(1), u.OptionalFloat.of(1), u.OptionalDouble.of(1));

        for (int i = 0; i < queries.size(); i++) {
            assertEquals(emptyValues.get(i), queries.get(i).get());
            assertEquals(emptyValues.get(i), firstQueries.get(i).get());
        }
        assertEquals(0, firstDao.uniqueValue());

        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("INSERT INTO user_account (age) VALUES (NULL)");
            for (int i = 0; i < queries.size(); i++) {
                assertEquals(nullValues.get(i), queries.get(i).get());
                assertEquals(nullValues.get(i), firstQueries.get(i).get());
            }
            assertEquals(0, firstDao.uniqueValue());

            stmt.executeUpdate("UPDATE user_account SET age = 1");
            for (int i = 0; i < queries.size(); i++) {
                assertEquals(oneValues.get(i), queries.get(i).get());
                assertEquals(oneValues.get(i), firstQueries.get(i).get());
            }
            assertEquals(1, firstDao.uniqueValue());

            stmt.executeUpdate("INSERT INTO user_account (age) VALUES (2)");
            for (final Throwables.Supplier<?, SQLException> query : queries) {
                assertThrows(DuplicateResultException.class, query::get);
            }
            for (int i = 0; i < firstQueries.size(); i++) {
                assertEquals(oneValues.get(i), firstQueries.get(i).get());
            }
            assertThrows(DuplicateResultException.class, firstDao::uniqueValue);
            assertEquals(u.OptionalInt.of(1), uniqueDao.queryForUniqueFirstRow());
        }
    }

    @Table("type_probe")
    public static class TypeProbe {
        @Id
        @ReadOnly
        private Long id;
        private char charVal;
        private java.sql.Date dateVal;
        private java.sql.Time timeVal;
        private java.sql.Timestamp tsVal;
        private byte[] bytesVal;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public char getCharVal() {
            return charVal;
        }

        public void setCharVal(final char charVal) {
            this.charVal = charVal;
        }

        public java.sql.Date getDateVal() {
            return dateVal;
        }

        public void setDateVal(final java.sql.Date dateVal) {
            this.dateVal = dateVal;
        }

        public java.sql.Time getTimeVal() {
            return timeVal;
        }

        public void setTimeVal(final java.sql.Time timeVal) {
            this.timeVal = timeVal;
        }

        public java.sql.Timestamp getTsVal() {
            return tsVal;
        }

        public void setTsVal(final java.sql.Timestamp tsVal) {
            this.tsVal = tsVal;
        }

        public byte[] getBytesVal() {
            return bytesVal;
        }

        public void setBytesVal(final byte[] bytesVal) {
            this.bytesVal = bytesVal;
        }
    }

    public interface TypeProbeDao extends CrudDao<TypeProbe, Long, TypeProbeDao> {
    }

    @Table("mixed_id_account")
    public static class MixedIdAccount {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface MixedIdAccountDao extends CrudDao<MixedIdAccount, Long, MixedIdAccountDao> {
    }

    private DataSource ds;
    private UserAccountDao dao;
    private TypeProbeDao typeDao;
    private MixedIdAccountDao mixedIdDao;

    private static UserAccount newUser(final String first, final String last, final int age) {
        final UserAccount u = new UserAccount();
        u.setFirstName(first);
        u.setLastName(last);
        u.setAge(age);
        u.setActive(true);
        return u;
    }

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:daoimpl_it;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS user_account (" + "id BIGINT AUTO_INCREMENT PRIMARY KEY, " + "first_name VARCHAR(64), "
                    + "last_name VARCHAR(64), " + "age INT, " + "active BOOLEAN)");

            // Typed table for the date/time/char/binary queryFor* accessors; one fixed row (id=1).
            st.execute("CREATE TABLE IF NOT EXISTS type_probe (" + "id BIGINT PRIMARY KEY, char_val CHAR(1), date_val DATE, time_val TIME, "
                    + "ts_val TIMESTAMP, bytes_val VARBINARY(16))");
            st.execute("CREATE TABLE IF NOT EXISTS mixed_id_account (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64))");
            st.execute("DELETE FROM type_probe");
            st.execute("INSERT INTO type_probe (id, char_val, date_val, time_val, ts_val, bytes_val) "
                    + "VALUES (1, 'A', DATE '2020-01-15', TIME '10:30:00', TIMESTAMP '2020-01-15 10:30:00', X'0102')");
        }

        dao = JdbcUtil.createDao(UserAccountDao.class, ds);
        typeDao = JdbcUtil.createDao(TypeProbeDao.class, ds);
        mixedIdDao = JdbcUtil.createDao(MixedIdAccountDao.class, ds);
    }

    @AfterAll
    public void dropDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS user_account");
            st.execute("DROP TABLE IF EXISTS type_probe");
            st.execute("DROP TABLE IF EXISTS mixed_id_account");
        }
    }

    @BeforeEach
    public void cleanTable() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE user_account");
            st.execute("TRUNCATE TABLE mixed_id_account RESTART IDENTITY");
        }
    }

    // A standalone ORDER BY satisfies paginate's ordering requirement and still receives the page LIMIT.
    @Test
    public void testPaginateWithStandaloneOrderByLimitsFirstPage() throws SQLException {
        final List<Long> ids = new ArrayList<>();

        for (int i = 0; i < 5; i++) {
            ids.add(dao.insert(newUser("P" + i, "Page", 20 + i)));
        }

        try (var pages = dao.paginate(Filters.orderBy("id"), 2, (query, previousPage) -> {
        })) {
            final Dataset firstPage = pages.first().orElseThrow();
            assertEquals(ids.subList(0, 2), idsOf(firstPage));
        }

        // A literal outer ORDER BY with a keyset placeholder pages through every row exactly once.
        final List<Long> pagedIds = new ArrayList<>();

        try (var pages = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2,
                (query, previousPage) -> query.setLong(1, previousPage == null ? 0 : idsOf(previousPage).get(previousPage.size() - 1)))) {
            pages.forEach(page -> pagedIds.addAll(idsOf(page)));
        }

        assertEquals(ids, pagedIds);
    }

    @ParameterizedTest
    @ValueSource(strings = { "/*+", "/*!" })
    void nestedCommentsWithSpecialPrefixesKeepThePredicateForCountsAndPages(final String opener) throws SQLException {
        for (int i = 0; i < 4; i++) {
            dao.insert(newUser("P" + i, "Page", 20 + i));
        }
        final String where = "id > 0 " + opener + " outer /* inner */ ORDER BY age LIMIT 1 */ AND age < 23";
        assertEquals(3, dao.count(Filters.expr(where)));

        final String literal = where + " ORDER BY id";
        final var predicate = Filters.expr(literal);

        assertEquals(3, dao.count(predicate));
        try (var pages = dao.paginate(predicate, 2, (query, previous) -> {
        })) {
            assertEquals(2, pages.first().orElseThrow().size());
        }
        assertEquals(literal, predicate.literal());
    }

    @Test
    void paginateAndCountHonorOnlyOuterClausesInLiteralPredicates() throws SQLException {
        for (int i = 0; i < 4; i++) {
            dao.insert(newUser("P" + i, "Page", 20 + i));
        }
        // H2 supports both dollar quoting and nested block comments. Neither changes the page limit.
        for (final String literal : List.of("first_name <> $$ LIMIT 99 $$ ORDER BY id", "id > 0 /* a /* b */ LIMIT 99 */ ORDER BY id",
                "id > 0 ORDER /* a /* b */ */ BY id", "id > 0 /* a /* b */ */ AND age > 1 /* c /* d */ */ ORDER BY id")) {
            final var expression = Filters.expr(literal);
            for (final Condition cond : List.of(expression, Filters.where(expression), Criteria.builder().where(expression).build())) {
                try (var pages = dao.paginate(cond, 2, (query, previous) -> {
                })) {
                    assertEquals(2, pages.first().orElseThrow().size(), literal);
                }
            }
        }
        assertEquals(4, dao.count(Filters.expr("age > 1. ORDER BY id")));
        assertEquals(4, dao.count(Filters.expr("age > 1 /* a /* b */ */ AND id > 0")));
        assertEquals(4, dao.count(Filters.where(Filters.expr("age > 1 /* a /* b */ */ AND id > 0 ORDER BY id"))));
        assertEquals(4, dao.count(Criteria.builder().where("age > 1 /* a /* b */ */ AND id > 0").orderBy("age").build()));
        final String nested = "/* a /* b */ */";
        dao.insert(newUser(nested, "Page", 24));
        final String predicate = "first_name = '" + nested + "' /* x /* y */ */ AND age = 24";
        assertEquals(1, dao.count(Filters.expr(predicate)));
        final Criteria criteria = Criteria.builder().where(predicate).orderBy("id").limit(1).build();
        try (var pages = dao.paginate(criteria, 2, (query, previous) -> {
        })) {
            assertEquals(1, pages.first().orElseThrow().size());
        }
        assertEquals(predicate, ((com.landawn.abacus.query.condition.SqlExpression) criteria.where().condition()).literal());
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB" })
    void hashCommentsAndEscapedQuotesAreRecognizedAcrossDaoRowQueries(final String product) throws SQLException {
        final BindDao mysql = JdbcUtil.createDao(BindDao.class, ds, SqlDialect.builder().productInfo(ProductInfo.of(product, "8")).build());
        for (int i = 0; i < 4; i++) {
            dao.insert(newUser("P" + i, "Page", 20 + i));
        }
        assertThrows(IllegalArgumentException.class, () -> mysql.paginate(Filters.expr("age >= 20 # ORDER BY id"), 2, (q, prev) -> {
        }));
        for (final String separator : List.of(" ", "\t", "\f")) {
            assertThrows(IllegalArgumentException.class, () -> mysql.paginate(Filters.expr("age >= 20 --" + separator + "ORDER BY id"), 2, (q, prev) -> {
            }));
        }
        final var arithmetic = Filters.expr("age--1 > 20 ORDER BY age");
        assertThrows(IllegalArgumentException.class, () -> dao.paginate(arithmetic, 2, (q, prev) -> {
        }));
        try (var pages = mysql.paginate(arithmetic, 2, (q, prev) -> {
        })) {
            assertNotNull(pages);
        }
        // H2 cannot execute MySQL's backslash-escaped quote. Building the lazy query still checks its outer ORDER BY.
        try (var pages = mysql.paginate(Filters.expr("first_name <> 'O\\'Brien' ORDER BY age"), 2, (q, prev) -> {
        })) {
            assertNotNull(pages);
        }

        final String filter = "age >= 20 # LIMIT 0\n AND age > 20 ORDER BY age";
        final String limited = "age > 20 # ' ignored\n ORDER BY age DESC LIMIT 1";
        try (var pages = mysql.paginate(Filters.expr(filter), 2, (q, prev) -> {
        })) {
            assertEquals(2, pages.first().orElseThrow().size());
        }
        assertEquals(23, mysql.findFirst(Filters.expr(limited)).get().getAge());
        for (final String expr : List.of(filter, limited)) {
            assertEquals(3, mysql.count(Filters.expr(expr)));
            assertEquals(3, mysql.count(Filters.where(Filters.expr(expr))));
            assertEquals(3, mysql.count(Criteria.builder().where(expr).build()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "H2", "SQL Server" })
    void literalOrderBySupportsPagingWithOrWithoutAPredicate(final String product) throws SQLException {
        final BindDao ordered = JdbcUtil.createDao(BindDao.class, ds, SqlDialect.builder().productInfo(ProductInfo.of(product, "12")).build());
        for (int i = 0; i < 4; i++) {
            dao.insert(newUser("P" + i, "Page", 20 + i));
        }
        for (final String prefix : List.of("", "age > 20 ", "id IN (SELECT id FROM user_account WHERE age > 20) ")) {
            final String literal = prefix + "ORDER /* note */ BY (age + 1) DESC, id ASC";
            final var expr = Filters.expr(literal);
            // A bare ORDER BY is a standalone clause. The query builder rejects it inside WHERE.
            final List<Condition> conditions = prefix.isEmpty() ? List.of(expr) : List.of(expr, Filters.where(expr), Criteria.builder().where(expr).build());
            for (final Condition cond : conditions) {
                try (var pages = ordered.paginate(List.of("age"), cond, 2, (q, prev) -> {
                })) {
                    final Dataset page = pages.first().orElseThrow();
                    assertEquals(2, page.size(), literal);
                    assertEquals(23, ((Number) page.get(0, 0)).intValue(), literal);
                    assertEquals(22, ((Number) page.get(1, 0)).intValue(), literal);
                }
                assertEquals(23, ordered.findFirst(cond).get().getAge(), literal);
            }
            assertEquals(literal, expr.literal());
        }
    }

    private static List<Long> idsOf(final Dataset page) {
        final String idColumn = page.columnNames().stream().filter("id"::equalsIgnoreCase).findFirst().orElseThrow();
        final List<Long> ids = new ArrayList<>();

        for (final Object id : page.getColumn(idColumn)) {
            ids.add(((Number) id).longValue());
        }

        return ids;
    }

    public interface DatasetTypingDao extends CrudDao<UserAccount, Long, DatasetTypingDao> {
        @Query("SELECT id, first_name, age * 2 AS double_age FROM user_account ORDER BY id")
        @FetchColumnByEntityClass(true)
        Dataset withEntityTypes() throws SQLException;

        @Query("SELECT id, first_name, age * 2 AS double_age FROM user_account ORDER BY id")
        @FetchColumnByEntityClass(false)
        Dataset withDefaultTypes() throws SQLException;
    }

    // FetchColumnByEntityClass only chooses how values are read; neither setting drops or renames columns.
    @Test
    public void testFetchColumnByEntityClassKeepsEveryColumnLabel() throws SQLException {
        dao.insert(newUser("Ada", "Lovelace", 36));
        final DatasetTypingDao typingDao = JdbcUtil.createDao(DatasetTypingDao.class, ds);

        for (final Dataset dataset : List.of(typingDao.withEntityTypes(), typingDao.withDefaultTypes())) {
            assertEquals(List.of("ID", "FIRST_NAME", "DOUBLE_AGE"), dataset.columnNames());
            assertEquals(1, dataset.size());
            assertEquals("Ada", dataset.getColumn("FIRST_NAME").get(0));
            assertEquals(72, ((Number) dataset.getColumn("DOUBLE_AGE").get(0)).intValue());
        }
    }

    // insert returns the generated key; getOrNull / get / exists round-trip the row.
    @Test
    public void testInsertAndGet() throws SQLException {
        final Long id = dao.insert(newUser("Ada", "Lovelace", 36));
        assertNotNull(id);

        final UserAccount loaded = dao.getOrNull(id);
        assertNotNull(loaded);
        assertEquals("Ada", loaded.getFirstName());
        assertEquals(36, loaded.getAge());

        final Optional<UserAccount> opt = dao.get(id);
        assertTrue(opt.isPresent());
        assertTrue(dao.exists(id));
        assertFalse(dao.exists(999999L));
    }

    // get with a restricted select-prop list only populates the requested columns.
    @Test
    public void testGet_SelectPropNames() throws SQLException {
        final Long id = dao.insert(newUser("Grace", "Hopper", 45));

        final UserAccount loaded = dao.getOrNull(id, List.of("id", "firstName"));
        assertNotNull(loaded);
        assertEquals("Grace", loaded.getFirstName());
        // lastName was not selected.
        assertEquals(null, loaded.getLastName());
    }

    // update(entity), update(prop,val,id) and update(map,id) all persist changes.
    @Test
    public void testUpdateVariants() throws SQLException {
        final Long id = dao.insert(newUser("Alan", "Turing", 41));

        final UserAccount u = dao.getOrNull(id);
        u.setAge(42);
        assertEquals(1, dao.update(u));
        assertEquals(42, dao.getOrNull(id).getAge());

        assertEquals(1, dao.update("lastName", "T.", id));
        assertEquals("T.", dao.getOrNull(id).getLastName());

        assertEquals(1, dao.update(Map.of("firstName", "Alan M.", "age", 43), id));
        final UserAccount after = dao.getOrNull(id);
        assertEquals("Alan M.", after.getFirstName());
        assertEquals(43, after.getAge());
    }

    // delete(entity) and deleteById remove the row.
    @Test
    public void testDeleteVariants() throws SQLException {
        final Long id1 = dao.insert(newUser("Del", "One", 20));
        final Long id2 = dao.insert(newUser("Del", "Two", 21));

        assertEquals(1, dao.deleteById(id1));
        assertFalse(dao.exists(id1));

        final UserAccount u2 = dao.getOrNull(id2);
        assertEquals(1, dao.delete(u2));
        assertFalse(dao.exists(id2));
    }

    // batchInsert / batchUpdate / batchDelete operate over collections.
    @Test
    public void testBatchOperations() throws SQLException {
        final List<UserAccount> users = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            users.add(newUser("Batch" + i, "User", 30 + i));
        }

        final List<Long> ids = dao.batchInsert(users);
        assertEquals(5, ids.size());

        final List<UserAccount> loaded = dao.list(Filters.eq("lastName", "User"));
        assertEquals(5, loaded.size());

        for (final UserAccount u : loaded) {
            u.setAge(u.getAge() + 100);
        }
        assertEquals(5, dao.batchUpdate(loaded));
        assertEquals(130, dao.getOrNull(ids.get(0)).getAge());

        assertEquals(5, dao.batchDelete(loaded));
        assertEquals(0, dao.count(Filters.eq("lastName", "User")));
    }

    @Test
    public void testBatchInsert_MixedGeneratedAndExplicitIds() throws SQLException {
        final MixedIdAccount explicitId1 = new MixedIdAccount();
        explicitId1.setName("Explicit-1");
        explicitId1.setId(10_000L);
        final MixedIdAccount generatedId1 = new MixedIdAccount();
        generatedId1.setName("Generated-1");
        final MixedIdAccount explicitId2 = new MixedIdAccount();
        explicitId2.setName("Explicit-2");
        explicitId2.setId(10_001L);
        final MixedIdAccount generatedId2 = new MixedIdAccount();
        generatedId2.setName("Generated-2");

        final List<Long> ids = mixedIdDao.batchInsert(List.of(explicitId1, generatedId1, explicitId2, generatedId2), 1);

        assertEquals(List.of(explicitId1.getId(), generatedId1.getId(), explicitId2.getId(), generatedId2.getId()), ids);
        assertEquals(10_000L, explicitId1.getId());
        assertEquals(10_001L, explicitId2.getId());
        assertNotNull(generatedId1.getId());
        assertNotNull(generatedId2.getId());
        assertEquals("Generated-1", mixedIdDao.getOrNull(generatedId1.getId()).getName());
        assertEquals("Generated-2", mixedIdDao.getOrNull(generatedId2.getId()).getName());
        assertEquals("Explicit-1", mixedIdDao.getOrNull(explicitId1.getId()).getName());
        assertEquals("Explicit-2", mixedIdDao.getOrNull(explicitId2.getId()).getName());
    }

    // Regression: the mixed generated/explicit-id batchInsert wrote each run's generated IDs back onto its entities
    // before the enclosing transaction committed. When a later run failed, the transaction rolled the earlier rows
    // back but those entities kept the IDs of rows that no longer existed (so a retry inserted them as explicit IDs).
    @Test
    public void testBatchInsert_MixedIds_FailureDoesNotLeaveRolledBackIdsOnEntities() throws SQLException {
        final MixedIdAccount existing = new MixedIdAccount();
        existing.setName("Existing");
        existing.setId(10_000L);
        mixedIdDao.insert(existing);

        final MixedIdAccount generatedId = new MixedIdAccount();
        generatedId.setName("Generated");
        final MixedIdAccount duplicateExplicitId = new MixedIdAccount();
        duplicateExplicitId.setName("Duplicate");
        duplicateExplicitId.setId(10_000L);

        assertThrows(SQLException.class, () -> mixedIdDao.batchInsert(List.of(generatedId, duplicateExplicitId), 10));

        assertEquals(null, generatedId.getId(), "an ID of a rolled-back row must not be written back");
        assertEquals(1, mixedIdDao.count(Filters.isNotNull("id")));
        assertFalse(mixedIdDao.findFirst(Filters.eq("name", "Generated")).isPresent());
    }

    @Test
    public void testBatchSave_MixedGeneratedAndExplicitIds() throws SQLException {
        final MixedIdAccount generatedId1 = new MixedIdAccount();
        generatedId1.setName("Generated-1");
        final MixedIdAccount explicitId1 = new MixedIdAccount();
        explicitId1.setName("Explicit-1");
        explicitId1.setId(10_000L);
        final MixedIdAccount generatedId2 = new MixedIdAccount();
        generatedId2.setName("Generated-2");
        final MixedIdAccount explicitId2 = new MixedIdAccount();
        explicitId2.setName("Explicit-2");
        explicitId2.setId(10_001L);

        mixedIdDao.batchSave(List.of(generatedId1, explicitId1, generatedId2, explicitId2), 1);

        assertEquals(4, mixedIdDao.count(Filters.isNotNull("id")));
        assertEquals("Explicit-1", mixedIdDao.getOrNull(10_000L).getName());
        assertEquals("Explicit-2", mixedIdDao.getOrNull(10_001L).getName());
        assertTrue(mixedIdDao.findFirst(Filters.eq("name", "Generated-1")).isPresent());
        assertTrue(mixedIdDao.findFirst(Filters.eq("name", "Generated-2")).isPresent());
    }

    @Table("composite_key_row")
    public static class CompositeKeyRow {
        @Id
        private Long tenantId;
        @Id
        private Long rowId;
        private String name;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface EntityIdRowDao extends CrudDao<CompositeKeyRow, com.landawn.abacus.util.EntityId, EntityIdRowDao> {
    }

    @Test
    public void testCompositeEntityIdBindsDeclaredKeysForReadsUpdatesAndDeletes() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY(tenant_id, row_id))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, 2, 'target'), (1, 3, 'other row'), (2, 2, 'other tenant')");
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build());
                final com.landawn.abacus.util.EntityId id = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L);

                assertTrue(entityDao.exists(id));
                assertEquals("target", entityDao.get(id).get().getName());
                assertEquals(1, entityDao.update(Map.of("name", "changed"), id));
                assertEquals("changed", entityDao.getOrNull(id).getName());
                assertEquals("other row", entityDao.getOrNull(com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 3L)).getName());
                assertEquals("other tenant", entityDao.getOrNull(com.landawn.abacus.util.EntityId.of("tenantId", 2L, "rowId", 2L)).getName());
                assertThrows(IllegalArgumentException.class, () -> entityDao.getOrNull((com.landawn.abacus.util.EntityId) null));
                assertEquals(1, entityDao.deleteById(id));
                assertFalse(entityDao.exists(id));
                assertEquals(2, entityDao.count(Filters.expr("1 = 1")));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    public interface UncheckedEntityIdRowDao extends UncheckedCrudDao<CompositeKeyRow, com.landawn.abacus.util.EntityId, UncheckedEntityIdRowDao> {
    }

    // batchGet/count(ids) matched a composite EntityId on the keys it CONTAINED (Filters.idToCond): an EntityId lacking a
    // component matched every row agreeing on the present one (batchGet threw DuplicateResultException over the two rows of
    // tenant 1, count counted both), while getOrNull/exists bind every declared id property and match nothing. All of them
    // match on every declared id property now; keys beyond the id properties stay ignored.
    @Test
    public void testBatchGetAndCount_CompositeEntityIdLackingComponentMatchesNoRow() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY(tenant_id, row_id))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, 2, 'target'), (1, 3, 'other row'), (2, 2, 'other tenant')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds, options);
                final UncheckedEntityIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedEntityIdRowDao.class, ds, options);
                final com.landawn.abacus.util.EntityId complete = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L);
                final com.landawn.abacus.util.EntityId lackingRowId = com.landawn.abacus.util.EntityId.of("tenantId", 1L);
                final com.landawn.abacus.util.EntityId lackingTenantId = com.landawn.abacus.util.EntityId.of("rowId", 2L);
                final com.landawn.abacus.util.EntityId nullRowId = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", null);
                final com.landawn.abacus.util.EntityId extraKey = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L, "name", "ignored");

                // The single-id semantics the batch paths now share.
                assertFalse(entityDao.exists(lackingRowId));
                assertFalse(entityDao.exists(nullRowId));

                assertTrue(entityDao.batchGet(List.of(lackingRowId)).isEmpty());
                assertTrue(entityDao.batchGet(List.of(lackingTenantId)).isEmpty());
                assertTrue(entityDao.batchGet(List.of(nullRowId)).isEmpty());
                assertTrue(uncheckedDao.batchGet(List.of(lackingRowId)).isEmpty());
                assertEquals(0, entityDao.count(List.of(lackingRowId)));
                assertEquals(0, entityDao.count(List.of(lackingTenantId)));
                assertEquals(0, entityDao.count(List.of(nullRowId)));
                assertEquals(0, uncheckedDao.count(List.of(lackingRowId)));

                // A complete id still matches, next to incomplete ones in the same and in their own chunk.
                final List<CompositeKeyRow> rows = entityDao.batchGet(List.of(lackingRowId, complete, nullRowId), null, 2);
                assertEquals(1, rows.size());
                assertEquals("target", rows.get(0).getName());
                assertEquals(1, entityDao.count(List.of(lackingRowId, complete, nullRowId)));
                assertEquals(1, uncheckedDao.batchGet(List.of(lackingRowId, complete, nullRowId), null, 2).size());
                assertEquals(1, uncheckedDao.count(List.of(lackingRowId, complete, nullRowId)));

                // Keys beyond the declared id properties are ignored, as getOrNull ignores them.
                assertEquals("target", entityDao.getOrNull(extraKey).getName());
                assertEquals("target", entityDao.batchGet(List.of(extraKey)).get(0).getName());
                assertEquals(1, entityDao.count(List.of(extraKey)));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    // batchGet/count(ids) match a composite EntityId on the declared id properties only, but de-duplicated the ids by their
    // full content: two EntityIds agreeing on the key and differing in an extra key were both kept and, in separate chunks,
    // returned/counted the same row twice. They are de-duplicated by the declared id properties now.
    @Test
    public void testBatchGetAndCount_CompositeEntityIdsDifferingBeyondTheIdPropertiesAreOneId() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY(tenant_id, row_id))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, 2, 'target'), (1, 3, 'other row')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds, options);
                final UncheckedEntityIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedEntityIdRowDao.class, ds, options);
                final com.landawn.abacus.util.EntityId complete = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L);
                final com.landawn.abacus.util.EntityId extraKey = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L, "name", "ignored");
                final com.landawn.abacus.util.EntityId otherRow = com.landawn.abacus.util.EntityId.of("rowId", 3L, "tenantId", 1L);
                final List<com.landawn.abacus.util.EntityId> ids = List.of(complete, extraKey, otherRow, complete);

                // One id per chunk: the duplicates used to be queried again.
                assertEquals(2, entityDao.batchGet(ids, null, 1).size());
                assertEquals(2, entityDao.batchGet(ids, null, 2).size());
                assertEquals(2, entityDao.count(ids));
                assertEquals(2, uncheckedDao.batchGet(ids, null, 1).size());
                assertEquals(2, uncheckedDao.count(ids));

                // count chunks 200 ids at a time: 201 ids of one row differing in an extra key straddled the boundary and counted
                // the row twice.
                final List<com.landawn.abacus.util.EntityId> manyOfOneRow = new ArrayList<>(201);

                for (int i = 0; i < 201; i++) {
                    manyOfOneRow.add(com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L, "name", "n" + i));
                }

                assertEquals(1, entityDao.count(manyOfOneRow));
                assertEquals(1, entityDao.batchGet(manyOfOneRow, null, 200).size());
                assertEquals(1, uncheckedDao.count(manyOfOneRow));
                assertEquals(1, uncheckedDao.batchGet(manyOfOneRow, null, 200).size());

                // An invalid id is rejected whatever its position: an EntityId with no keys shares its de-duplication key with one
                // lacking every declared id property and was dropped silently when it came second.
                final com.landawn.abacus.util.EntityId noKeys = com.landawn.abacus.util.Seid.of("Row");
                final com.landawn.abacus.util.EntityId noIdKeys = com.landawn.abacus.util.EntityId.of("name", "ignored");
                assertThrows(IllegalArgumentException.class, () -> entityDao.batchGet(List.of(noKeys, noIdKeys)));
                assertThrows(IllegalArgumentException.class, () -> entityDao.batchGet(List.of(noIdKeys, noKeys)));
                assertThrows(IllegalArgumentException.class, () -> entityDao.count(List.of(noIdKeys, noKeys)));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchGet(List.of(noIdKeys, noKeys)));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.count(List.of(noIdKeys, noKeys)));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    // batchUpsert matches by the match properties (the id properties here), every one of them: a key holding null for a NOT
    // NULL id column matches no row, so the entity is inserted (and rejected by the database); the row sharing the present
    // component is untouched. A guard: the key is built from every match property, so it can never be incomplete.
    @Test
    public void testBatchUpsert_CompositeIdWithNullComponentDoesNotUpdateRowSharingTheOtherComponent() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY(tenant_id, row_id))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, 2, 'target')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds, options);
                final UncheckedEntityIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedEntityIdRowDao.class, ds, options);
                final com.landawn.abacus.util.EntityId complete = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L);

                final CompositeKeyRow partial = new CompositeKeyRow();
                partial.setTenantId(1L);
                partial.setName("upserted");

                assertThrows(SQLException.class, () -> entityDao.batchUpsert(List.of(partial)));
                assertEquals("target", entityDao.getOrNull(complete).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));

                assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> uncheckedDao.batchUpsert(List.of(partial)));
                assertEquals("target", entityDao.getOrNull(complete).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));

                // A complete key pairs with its row.
                final CompositeKeyRow update = newCompositeKeyRow(1, 2, "updated");
                assertEquals("updated", entityDao.batchUpsert(List.of(update)).get(0).getName());
                assertEquals("updated", entityDao.getOrNull(complete).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    // A null component of a composite EntityId rendered as IS NULL (Filters.idToCond), which matched every row holding NULL
    // in a nullable key column: batchGet/count returned/counted them (two of them: DuplicateResultException from batchGet)
    // and refresh raised DuplicateResultException, while getOrNull/exists bind NULL and match nothing. A null component
    // matches no row on every path now.
    @Test
    public void testCompositeEntityIdNullComponentMatchesNoRow_NullableKeyColumn() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, NULL, 'null row'), (1, NULL, 'another null row'), (1, 2, 'target')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds, options);
                final UncheckedEntityIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedEntityIdRowDao.class, ds, options);
                final com.landawn.abacus.util.EntityId nullRowId = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", null);
                final com.landawn.abacus.util.EntityId complete = com.landawn.abacus.util.EntityId.of("tenantId", 1L, "rowId", 2L);

                assertFalse(entityDao.exists(nullRowId));
                assertTrue(entityDao.batchGet(List.of(nullRowId)).isEmpty());
                assertEquals(0, entityDao.count(List.of(nullRowId)));
                assertEquals("target", entityDao.batchGet(List.of(nullRowId, complete)).get(0).getName());
                assertEquals(1, entityDao.count(List.of(nullRowId, complete)));
                assertTrue(uncheckedDao.batchGet(List.of(nullRowId)).isEmpty());
                assertEquals(0, uncheckedDao.count(List.of(nullRowId)));

                final CompositeKeyRow stale = new CompositeKeyRow();
                stale.setTenantId(1L);
                stale.setName("stale");
                assertFalse(entityDao.refresh(stale));
                assertFalse(entityDao.refresh(stale, List.of("name")));
                assertFalse(uncheckedDao.refresh(stale));
                assertFalse(uncheckedDao.refresh(stale, List.of("name")));
                assertEquals("stale", stale.getName());
                // batchRefresh loads through batchGet: left unrefreshed as well.
                assertEquals(0, entityDao.batchRefresh(List.of(stale)));
                assertEquals(0, uncheckedDao.batchRefresh(List.of(stale), List.of("name")));
                assertEquals("stale", stale.getName());

                final CompositeKeyRow current = newCompositeKeyRow(1, 2, "old");
                assertTrue(entityDao.refresh(current));
                assertEquals("target", current.getName());
                current.setName("old again");
                assertEquals(1, uncheckedDao.batchRefresh(List.of(current, stale)));
                assertEquals("target", current.getName());
                assertEquals("stale", stale.getName());
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    // The same for composite ids given as id beans: Filters.anyOfAllEqual rendered a null id property as IS NULL, so
    // batchGet/count(ids) with an id class or the entity itself as the id type returned/counted every row holding NULL in a
    // nullable key column (two of them: DuplicateResultException from batchGet) that getOrNull/exists (binding NULL) do not
    // find. A null component matches no row on the batch paths as well now.
    @Test
    public void testBatchGetAndCount_CompositeBeanIdNullComponentMatchesNoRow_NullableKeyColumn() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, NULL, 'null row'), (1, NULL, 'another null row'), (1, 2, 'target')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final CompositeRefreshDao idClassDao = JdbcUtil.createDao(CompositeRefreshDao.class, ds, options);
                final UncheckedCompositeRefreshDao uncheckedIdClassDao = JdbcUtil.createDao(UncheckedCompositeRefreshDao.class, ds, options);
                final EntityAsCompositeIdDao entityAsIdDao = JdbcUtil.createDao(EntityAsCompositeIdDao.class, ds, options);
                final UncheckedEntityAsCompositeIdDao uncheckedEntityAsIdDao = JdbcUtil.createDao(UncheckedEntityAsCompositeIdDao.class, ds, options);

                final GeneratedKeyRowId nullRowId = new GeneratedKeyRowId();
                nullRowId.setTenantId(1L);
                final GeneratedKeyRowId complete = new GeneratedKeyRowId();
                complete.setTenantId(1L);
                complete.setRowId(2L);
                final CompositeKeyRow nullRowIdEntity = new CompositeKeyRow();
                nullRowIdEntity.setTenantId(1L);
                nullRowIdEntity.setName("ignored");
                final CompositeKeyRow completeEntity = newCompositeKeyRow(1, 2, "ignored");

                // The single-id semantics the batch paths now share.
                assertFalse(idClassDao.exists(nullRowId));
                assertFalse(entityAsIdDao.exists(nullRowIdEntity));

                assertTrue(idClassDao.batchGet(List.of(nullRowId)).isEmpty());
                assertEquals(0, idClassDao.count(List.of(nullRowId)));
                assertTrue(uncheckedIdClassDao.batchGet(List.of(nullRowId)).isEmpty());
                assertEquals(0, uncheckedIdClassDao.count(List.of(nullRowId)));
                assertTrue(entityAsIdDao.batchGet(List.of(nullRowIdEntity)).isEmpty());
                assertEquals(0, entityAsIdDao.count(List.of(nullRowIdEntity)));
                assertTrue(uncheckedEntityAsIdDao.batchGet(List.of(nullRowIdEntity)).isEmpty());
                assertEquals(0, uncheckedEntityAsIdDao.count(List.of(nullRowIdEntity)));

                // A complete id still matches, next to one that can't and a null id, in the same and in its own chunk.
                final List<CompositeKeyRow> rows = idClassDao.batchGet(Arrays.asList(nullRowId, null, complete), null, 2);
                assertEquals(1, rows.size());
                assertEquals("target", rows.get(0).getName());
                assertEquals(1, idClassDao.count(Arrays.asList(nullRowId, null, complete)));
                assertEquals(1, uncheckedIdClassDao.batchGet(Arrays.asList(nullRowId, null, complete), null, 1).size());
                assertEquals("target", entityAsIdDao.batchGet(List.of(nullRowIdEntity, completeEntity), null, 1).get(0).getName());
                assertEquals(1, entityAsIdDao.count(List.of(nullRowIdEntity, completeEntity)));
                assertEquals("target", uncheckedEntityAsIdDao.batchGet(List.of(nullRowIdEntity, completeEntity)).get(0).getName());
                assertEquals(1, uncheckedEntityAsIdDao.count(List.of(nullRowIdEntity, completeEntity)));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    // A plain (non-CRUD) Dao declares no ID type.
    public interface CompositeKeyRowDao extends Dao<CompositeKeyRow, CompositeKeyRowDao> {
    }

    public interface CompositeRefreshDao extends CrudDao<CompositeKeyRow, GeneratedKeyRowId, CompositeRefreshDao> {
    }

    public interface UncheckedCompositeRefreshDao extends UncheckedCrudDao<CompositeKeyRow, GeneratedKeyRowId, UncheckedCompositeRefreshDao> {
    }

    @Test
    public void testRefreshSupportsDeclaredCompositeIdBeans() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS composite_key_row (tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY (tenant_id, row_id))");
            st.execute("DELETE FROM composite_key_row");
            st.execute("INSERT INTO composite_key_row VALUES (1, 2, 'current')");
        }

        try {
            final CompositeRefreshDao checked = JdbcUtil.createDao(CompositeRefreshDao.class, ds);
            final UncheckedCompositeRefreshDao unchecked = JdbcUtil.createDao(UncheckedCompositeRefreshDao.class, ds);
            final CompositeKeyRow row = newCompositeKeyRow(1, 2, "stale");
            assertTrue(checked.refresh(row, List.of("name")));
            assertEquals("current", row.getName());
            row.setName("stale again");
            assertTrue(unchecked.refresh(row));
            assertEquals("current", row.getName());
            assertEquals(1L, row.getTenantId());
            assertEquals(2L, row.getRowId());

            final CompositeKeyRow missing = newCompositeKeyRow(2, 2, "unchanged");
            assertFalse(checked.refresh(missing));
            assertFalse(unchecked.refresh(missing, List.of("name")));
            assertEquals("unchanged", missing.getName());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS composite_key_row");
            }
        }
    }

    @SuppressWarnings("rawtypes")
    public interface RawMapIdDao extends CrudDao<CompositeKeyRow, Map, RawMapIdDao> {
    }

    public interface MapIdDao extends CrudDao<CompositeKeyRow, Map<String, Object>, MapIdDao> {
    }

    // A Map ID type is not supported (ids are read from and returned as EntityId/bean/record instances): it is rejected
    // with a message naming the problem instead of "must be EntityId/Entity/Record" or "Failed to resolve ... type parameters".
    @Test
    public void testCreateDao_MapIdTypeRejected() {
        for (final Class<? extends CrudDao> daoClass : List.<Class<? extends CrudDao>> of(RawMapIdDao.class, MapIdDao.class)) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoClass, ds));
            assertTrue(e.getMessage().contains("can't be a Map"), e.getMessage());
        }
    }

    public static class TenantOnlyId {
        private Long tenantId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }
    }

    public interface TenantOnlyIdDao extends CrudDao<CompositeKeyRow, TenantOnlyId, TenantOnlyIdDao> {
    }

    public record TenantOnlyIdRecord(Long tenantId) {
    }

    public interface TenantOnlyIdRecordDao extends CrudDao<CompositeKeyRow, TenantOnlyIdRecord, TenantOnlyIdRecordDao> {
    }

    // A composite id class lacking one of the entity's id properties was accepted and every id-based call failed with a
    // NullPointerException; it is rejected at DAO creation, naming the missing property.
    @Test
    public void testCreateDao_CompositeIdClassMissingIdPropertyRejected() {
        for (final Class<? extends CrudDao> daoClass : List.<Class<? extends CrudDao>> of(TenantOnlyIdDao.class, TenantOnlyIdRecordDao.class)) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoClass, ds));
            assertTrue(e.getMessage().contains("has no property: rowId"), e.getMessage());
        }

        // Guard: a complete id class is still accepted.
        assertNotNull(JdbcUtil.createDao(CompositeRefreshDao.class, ds));
    }

    public abstract static class BaseWithId<K> {
        @Id
        private K id;

        public K getId() {
            return id;
        }

        public void setId(final K id) {
            this.id = id;
        }
    }

    @Table("generic_id_account")
    public static class GenericIdAccount extends BaseWithId<Long> {
        public String name;
    }

    public interface GenericIdAccountDao extends CrudDao<GenericIdAccount, Long, GenericIdAccountDao> {
    }

    public interface WrongInheritedIdDao extends CrudDao<GenericIdAccount, String, WrongInheritedIdDao> {
    }

    @Test
    public void inheritedIdValidationUsesTheConcretePropertyType() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE generic_id_account (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64))");
            try {
                final GenericIdAccountDao dao = JdbcUtil.createDao(GenericIdAccountDao.class, ds);
                final GenericIdAccount account = new GenericIdAccount();
                account.name = "inherited";
                final Long id = dao.insert(account);
                assertNotNull(id);
                assertEquals(id, account.getId());
                assertEquals(id, dao.getOrNull(id).getId());

                final IllegalArgumentException mismatch = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongInheritedIdDao.class, ds));
                assertTrue(mismatch.getMessage().contains("id property type: class java.lang.Long"), mismatch.getMessage());
            } finally {
                st.execute("DROP TABLE generic_id_account");
            }
        }
    }

    @Table("field_only_account")
    public static class FieldOnlyAccount {
        @Id
        public long id;
        public String name;
    }

    public interface FieldOnlyAccountDao extends CrudDao<FieldOnlyAccount, Long, FieldOnlyAccountDao> {
    }

    public interface MismatchedFieldOnlyIdDao extends CrudDao<FieldOnlyAccount, String, MismatchedFieldOnlyIdDao> {
    }

    public interface FieldOnlyAccountKeyedDao extends CrudDao<FieldOnlyAccount, Long, FieldOnlyAccountKeyedDao> {
        @Query("SELECT id, name FROM field_only_account ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MappedByKey
        Map<Long, FieldOnlyAccount> mapById() throws SQLException;

        @Query("SELECT id, name FROM field_only_account ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById
        List<FieldOnlyAccount> listMergedById() throws SQLException;
    }

    // @MappedByKey/@MergedById naming a property that is a public field without a getter were rejected at DAO creation
    // ("No method found by mapped key/merged id"), although the query function reads such properties through the bean
    // info (entityInfo.getPropInfo), as every other DAO path does.
    @Test
    public void testCreateDao_MappedByKeyAndMergedByIdOnFieldOnlyProperty() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS field_only_account (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
        }

        try {
            final FieldOnlyAccountKeyedDao keyedDao = JdbcUtil.createDao(FieldOnlyAccountKeyedDao.class, ds);
            final FieldOnlyAccount account = new FieldOnlyAccount();
            account.name = "keyed";

            final Long id = keyedDao.insert(account);

            final Map<Long, FieldOnlyAccount> byId = keyedDao.mapById();
            assertEquals(1, byId.size());
            assertEquals("keyed", byId.get(id).name);

            final List<FieldOnlyAccount> merged = keyedDao.listMergedById();
            assertEquals(1, merged.size());
            assertEquals(id.longValue(), merged.get(0).id);
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS field_only_account");
            }
        }
    }

    // An entity whose id property is a public field without a getter (a bean property for Beans.isBeanClass) failed CrudDao
    // creation with a NullPointerException while the declared 'ID' type was checked against the id property's type.
    @Test
    public void testCreateDao_FieldOnlyIdPropertyIsCheckedAndUsable() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS field_only_account (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
        }

        try {
            final FieldOnlyAccountDao fieldOnlyDao = JdbcUtil.createDao(FieldOnlyAccountDao.class, ds);
            final FieldOnlyAccount account = new FieldOnlyAccount();
            account.name = "field";

            final Long id = fieldOnlyDao.insert(account);
            assertEquals(id.longValue(), account.id);
            assertEquals("field", fieldOnlyDao.getOrNull(id).name);

            // The declared 'ID' type is still checked against the field's type.
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(MismatchedFieldOnlyIdDao.class, ds));
            assertTrue(e.getMessage().contains("is not assignable from the id property type: long"), e.getMessage());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS field_only_account");
            }
        }
    }

    // An INSERT into another table from a DAO whose entity has a long id was rejected at creation for an int return type;
    // its int key, read with the entity's id type (Long), is returned as the declared type.
    public interface AuditLogDao extends Dao<UserAccount, AuditLogDao> {
        @Query("INSERT INTO audit_log (msg) VALUES (?)")
        int log(String msg) throws SQLException;

        @Query("INSERT INTO audit_log (msg) VALUES (?)")
        Optional<Integer> logReturningOptional(String msg) throws SQLException;

        @Query(value = "INSERT INTO audit_log (msg) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Integer> logAll(List<String> msgs) throws SQLException;
    }

    // upsert matches a key component holding NULL with IS NULL, but the write-back used the by-id UPDATE, which binds
    // that component as `= NULL` and updates no row: the caller got the merged entity although the row was unchanged.
    @Test
    public void testUpsert_NullableCompositeKeyUpdatesTheMatchedRow() throws SQLException {
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE entity_id_record(tenant_id BIGINT, row_id BIGINT, name VARCHAR(64))");
            try {
                statement.executeUpdate("INSERT INTO entity_id_record VALUES(1, NULL, 'original')");
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().targetTableName("entity_id_record").build();
                final EntityIdRowDao entityDao = JdbcUtil.createDao(EntityIdRowDao.class, ds, options);
                final UncheckedEntityIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedEntityIdRowDao.class, ds, options);

                final CompositeKeyRow partial = new CompositeKeyRow();
                partial.setTenantId(1L);
                partial.setName("updated");

                assertEquals("updated", entityDao.upsert(partial).getName());
                assertEquals("updated", entityDao.list(Filters.expr("tenant_id = 1 AND row_id IS NULL")).get(0).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));

                final CompositeKeyRow uncheckedPartial = new CompositeKeyRow();
                uncheckedPartial.setTenantId(1L);
                uncheckedPartial.setName("unchecked updated");

                assertEquals("unchecked updated", uncheckedDao.upsert(uncheckedPartial).getName());
                assertEquals("unchecked updated", entityDao.list(Filters.expr("tenant_id = 1 AND row_id IS NULL")).get(0).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));

                final CompositeKeyRow batchPartial = new CompositeKeyRow();
                batchPartial.setTenantId(1L);
                batchPartial.setName("batch updated");

                assertEquals("batch updated", entityDao.batchUpsert(List.of(batchPartial)).get(0).getName());
                assertEquals("batch updated", entityDao.list(Filters.expr("tenant_id = 1 AND row_id IS NULL")).get(0).getName());
                assertEquals(1, entityDao.count(Filters.expr("1 = 1")));
            } finally {
                statement.executeUpdate("DROP TABLE entity_id_record");
            }
        }
    }

    @Test
    public void testCustomInsert_IntoAnotherTableReturnsItsKeyAsTheDeclaredType() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS audit_log");
            st.execute("CREATE TABLE audit_log (id INT AUTO_INCREMENT PRIMARY KEY, msg VARCHAR(64))");
        }

        try {
            final AuditLogDao auditDao = JdbcUtil.createDao(AuditLogDao.class, ds);

            assertEquals(1, auditDao.log("a"));
            assertEquals(Integer.valueOf(2), auditDao.logReturningOptional("b").get());
            assertEquals(List.of(3, 4), auditDao.logAll(List.of("c", "d")));

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM audit_log")) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS audit_log");
            }
        }
    }

    // The generated-key request used the DAO entity's id column ("id") for every custom INSERT. A table whose key has
    // another name made H2 reject the prepared statement ("Column \"id\" not found"); the keys must be requested by
    // name only when the statement can insert the DAO entity.
    @Test
    public void testCustomInsert_IntoAnotherTableWithDifferentlyNamedKeyReturnsItsKey() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS audit_log");
            st.execute("CREATE TABLE audit_log (log_id INT AUTO_INCREMENT PRIMARY KEY, msg VARCHAR(64))");
        }

        try {
            final AuditLogDao auditDao = JdbcUtil.createDao(AuditLogDao.class, ds);

            assertEquals(1, auditDao.log("a"));
            assertEquals(Integer.valueOf(2), auditDao.logReturningOptional("b").get());
            assertEquals(List.of(3, 4), auditDao.logAll(List.of("c", "d")));

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM audit_log")) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS audit_log");
            }
        }
    }

    // A plain Dao returns a composite id as a Seid (an EntityId): a custom insert declared to return Seid was rejected.
    public interface SeidInsertDao extends Dao<CompositeKeyRow, SeidInsertDao> {
        @Query("INSERT INTO composite_key_row (tenant_id, row_id, name) VALUES (:tenantId, :rowId, :name)")
        com.landawn.abacus.util.Seid insertRow(CompositeKeyRow row) throws SQLException;

        @Query("INSERT INTO composite_key_row (tenant_id, row_id, name) VALUES (:tenantId, :rowId, :name)")
        com.landawn.abacus.util.EntityId insertRowAsEntityId(CompositeKeyRow row) throws SQLException;

        @Query(value = "INSERT INTO composite_key_row (tenant_id, row_id, name) VALUES (:tenantId, :rowId, :name)", batch = true)
        List<com.landawn.abacus.util.Seid> batchInsertRows(List<CompositeKeyRow> rows) throws SQLException;
    }

    public interface NarrowCompositeIdInsertDao extends Dao<CompositeKeyRow, NarrowCompositeIdInsertDao> {
        @Query("INSERT INTO composite_key_row (tenant_id, row_id, name) VALUES (:tenantId, :rowId, :name)")
        Long insertRow(CompositeKeyRow row) throws SQLException;
    }

    @Test
    public void testCustomInsert_CompositeIdReturnedAsSeid() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS composite_key_row (tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY (tenant_id, row_id))");
            st.execute("DELETE FROM composite_key_row");
        }

        try {
            final SeidInsertDao seidDao = JdbcUtil.createDao(SeidInsertDao.class, ds);

            final com.landawn.abacus.util.Seid id = seidDao.insertRow(newCompositeKeyRow(1, 2, "a"));
            assertEquals(Long.valueOf(1L), id.<Long> get("tenantId"));
            assertEquals(Long.valueOf(2L), id.<Long> get("rowId"));

            final com.landawn.abacus.util.EntityId entityId = seidDao.insertRowAsEntityId(newCompositeKeyRow(1, 3, "b"));
            assertEquals(Long.valueOf(3L), entityId.<Long> get("rowId"));

            final List<com.landawn.abacus.util.Seid> ids = seidDao.batchInsertRows(List.of(newCompositeKeyRow(2, 1, "c"), newCompositeKeyRow(2, 2, "d")));
            assertEquals(List.of(1L, 2L), Stream.of(ids).map(it -> it.get("rowId")).toList());

            // Guard: a type the returned id isn't is still rejected.
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NarrowCompositeIdInsertDao.class, ds));
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS composite_key_row");
            }
        }
    }

    private static CompositeKeyRow newCompositeKeyRow(final long tenantId, final long rowId, final String name) {
        final CompositeKeyRow row = new CompositeKeyRow();
        row.setTenantId(tenantId);
        row.setRowId(rowId);
        row.setName(name);
        return row;
    }

    // The entity class itself declared as the (composite) ID type.
    public interface EntityAsCompositeIdDao extends CrudDao<CompositeKeyRow, CompositeKeyRow, EntityAsCompositeIdDao> {
    }

    public interface UncheckedEntityAsCompositeIdDao extends UncheckedCrudDao<CompositeKeyRow, CompositeKeyRow, UncheckedEntityAsCompositeIdDao> {
    }

    // update(Map, id) matched a bean/record composite id on EVERY property of the id object (Filters.allEqual(id)): with the
    // entity class as the ID type its non-id property (name) joined the WHERE clause, so the row was missed. Like
    // getOrNull/exists/deleteById and batchGet, only the id properties may locate the row.
    @Test
    public void testUpdateByCompositeBeanIdMatchesOnlyIdProperties() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS composite_key_row (tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY (tenant_id, row_id))");
            st.execute("DELETE FROM composite_key_row");
            st.execute("INSERT INTO composite_key_row VALUES (1, 2, 'current')");
        }

        try {
            final EntityAsCompositeIdDao entityAsIdDao = JdbcUtil.createDao(EntityAsCompositeIdDao.class, ds);
            final CompositeKeyRow id = newCompositeKeyRow(1, 2, null);

            assertTrue(entityAsIdDao.exists(id));
            assertEquals(1, entityAsIdDao.update(Map.of("name", "renamed"), id));
            assertEquals("renamed", entityAsIdDao.getOrNull(id).getName());

            // A stale non-id value on the id object must not change which row is updated.
            assertEquals(1, entityAsIdDao.update("name", "renamed again", newCompositeKeyRow(1, 2, "stale")));
            assertEquals("renamed again", entityAsIdDao.getOrNull(id).getName());
            assertEquals(0, entityAsIdDao.update(Map.of("name", "missing"), newCompositeKeyRow(2, 2, null)));

            final UncheckedEntityAsCompositeIdDao uncheckedEntityAsIdDao = JdbcUtil.createDao(UncheckedEntityAsCompositeIdDao.class, ds);
            assertEquals(1, uncheckedEntityAsIdDao.update(Map.of("name", "unchecked"), newCompositeKeyRow(1, 2, "stale")));
            assertEquals("unchecked", uncheckedEntityAsIdDao.getOrNull(id).getName());

            // A dedicated ID class (id properties only) keeps working.
            final GeneratedKeyRowId keyId = new GeneratedKeyRowId();
            keyId.setTenantId(1L);
            keyId.setRowId(2L);
            assertEquals(1, JdbcUtil.createDao(CompositeRefreshDao.class, ds).update(Map.of("name", "by id class"), keyId));
            assertEquals("by id class", entityAsIdDao.getOrNull(id).getName());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS composite_key_row");
            }
        }
    }

    // save/batchSave on a plain Dao whose entity has a composite @Id used to fail with a NullPointerException: with no
    // declared ID type, the composite ID was built as an instance of the (null) ID class.
    @Test
    public void testSaveAndBatchSave_NonCrudDaoWithCompositeId() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS composite_key_row (tenant_id BIGINT, row_id BIGINT, name VARCHAR(64), PRIMARY KEY (tenant_id, row_id))");
            st.execute("DELETE FROM composite_key_row");
        }

        try {
            final CompositeKeyRowDao compositeDao = JdbcUtil.createDao(CompositeKeyRowDao.class, ds);

            compositeDao.save(newCompositeKeyRow(1, 1, "single"));
            compositeDao.batchSave(List.of(newCompositeKeyRow(1, 2, "batch-1"), newCompositeKeyRow(2, 1, "batch-2")), 1);
            compositeDao.batchSave(List.of(newCompositeKeyRow(3, 1, "batch-3")));

            assertEquals(4, compositeDao.count(Filters.isNotNull("tenantId")));
            assertEquals("batch-2", compositeDao.findOnlyOne(Filters.and(Filters.eq("tenantId", 2L), Filters.eq("rowId", 1L))).get().getName());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS composite_key_row");
            }
        }
    }

    @Table("generated_key_row")
    public static class GeneratedKeyRow {
        @Id
        private Long tenantId;
        @Id
        private Long rowId;
        private String name;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // Composite ID class without @Id annotations: its properties are matched to the entity's @Id properties by name.
    public static class GeneratedKeyRowId {
        private Long tenantId;
        private Long rowId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }
    }

    public interface GeneratedKeyRowDao extends CrudDao<GeneratedKeyRow, GeneratedKeyRowId, GeneratedKeyRowDao> {
    }

    // batchInsert re-checked the generated composite IDs with the generic default-ID test, which treats any bean whose
    // class declares no @Id property as "all default", so the generated IDs were dropped and never set on the entities.
    @Test
    public void testBatchInsert_GeneratedCompositeIdOfIdClassWithoutIdAnnotation_IsSetOnEntities() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS generated_key_row (tenant_id BIGINT DEFAULT 7, row_id BIGINT AUTO_INCREMENT, name VARCHAR(64), "
                    + "PRIMARY KEY (tenant_id, row_id))");
            st.execute("DELETE FROM generated_key_row");
        }

        try {
            final GeneratedKeyRowDao generatedKeyDao = JdbcUtil.createDao(GeneratedKeyRowDao.class, ds);
            final GeneratedKeyRow first = new GeneratedKeyRow();
            first.setName("first");
            final GeneratedKeyRow second = new GeneratedKeyRow();
            second.setName("second");

            final List<GeneratedKeyRowId> ids = generatedKeyDao.batchInsert(List.of(first, second));

            assertEquals(2, ids.size());
            assertEquals(7L, first.getTenantId());
            assertEquals(7L, second.getTenantId());
            assertNotNull(first.getRowId());
            assertNotNull(second.getRowId());
            assertTrue(first.getRowId() < second.getRowId());
            assertEquals(first.getRowId(), ids.get(0).getRowId());
            assertEquals(second.getRowId(), ids.get(1).getRowId());
            assertThrows(IllegalArgumentException.class, () -> generatedKeyDao.batchDeleteByIds(Arrays.asList((GeneratedKeyRowId) null)));
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS generated_key_row");
            }
        }
    }

    // list / count / findFirst with a Condition exercise the query-builder execution path.
    @Test
    public void testQueryByCondition() throws SQLException {
        dao.insert(newUser("Q1", "Cond", 18));
        dao.insert(newUser("Q2", "Cond", 25));
        dao.insert(newUser("Q3", "Cond", 25));

        assertEquals(3, dao.count(Filters.eq("lastName", "Cond")));
        assertEquals(2, dao.list(Filters.eq("age", 25)).size());

        final Optional<UserAccount> first = dao.findFirst(Filters.eq("firstName", "Q1"));
        assertTrue(first.isPresent());
        assertEquals(18, first.get().getAge());
    }

    // count(cond) counts the matching records: a LIMIT/OFFSET or ORDER BY on the condition used to be applied to the single
    // COUNT(*) row, so an OFFSET skipped it (count 0) and ORDER BY failed with an aggregate error.
    @Test
    public void testCount_IgnoresLimitOffsetAndOrderBy() throws SQLException {
        dao.insert(newUser("Q1", "Cond", 18));
        dao.insert(newUser("Q2", "Cond", 25));
        dao.insert(newUser("Q3", "Cond", 25));
        dao.insert(newUser("Q4", "Other", 25));

        final Condition byLastName = Filters.eq("lastName", "Cond");

        assertEquals(3, dao.count(Criteria.builder().where(byLastName).limit(2).build()));
        assertEquals(3, dao.count(Criteria.builder().where(byLastName).limit(2, 1).build()));
        assertEquals(3, dao.count(Criteria.builder().where(byLastName).orderBy("id").limit(2, 1).build()));
        assertEquals(3, dao.count(Criteria.builder().where(byLastName).orderBy("id").build()));
        assertEquals(4, dao.count(Filters.limit(2, 1)));
        assertEquals(1, dao.count(Criteria.builder().where(Filters.eq("age", 18)).limit(1, 5).build()));
    }

    // The same for an outer LIMIT/OFFSET/ORDER BY written at the end of a literal condition: it used to be used verbatim,
    // so an OFFSET made the count 0 and ORDER BY failed next to the aggregate.
    @Test
    public void testCount_IgnoresTrailingLimitOffsetAndOrderByOfLiteralCondition() throws SQLException {
        dao.insert(newUser("Q1", "Cond", 18));
        dao.insert(newUser("Q2", "Cond", 25));
        dao.insert(newUser("Q3", "Cond", 25));
        dao.insert(newUser("Q4", "Other", 25));

        assertEquals(3, dao.count(Filters.expr("last_name = 'Cond' LIMIT 1 OFFSET 1")));
        assertEquals(3, dao.count(Filters.expr("last_name = 'Cond' ORDER BY id")));
        assertEquals(3, dao.count(Filters.expr("last_name = 'Cond' ORDER BY id OFFSET 1 ROWS FETCH NEXT 1 ROWS ONLY")));
        assertEquals(3, dao.count(Criteria.builder().where(Filters.expr("last_name = 'Cond' ORDER BY id LIMIT 1 OFFSET 1")).build()));
        assertEquals(3, dao.count(Filters.where(Filters.expr("last_name = 'Cond' LIMIT 1 OFFSET 1"))));
        assertEquals(4, dao.count(Filters.expr("ORDER BY id LIMIT 1 OFFSET 1")));

        // Unchanged: clauses inside a subquery, a quoted literal or a comment, and a literal with its own GROUP BY.
        assertEquals(2, dao.count(Filters.expr("id IN (SELECT id FROM user_account WHERE last_name = 'Cond' ORDER BY id LIMIT 2)")));
        assertEquals(4, dao.count(Filters.expr("last_name <> 'x LIMIT 1 OFFSET 1'")));
        assertEquals(3, dao.count(Filters.expr("last_name = 'Cond' -- LIMIT 1 OFFSET 1")));
        assertEquals(3, dao.count(Filters.expr("age > 0 GROUP BY age ORDER BY age DESC LIMIT 1")));
    }

    // upsert inserts when absent and updates when the unique-prop match exists.
    @Test
    public void testUpsert() throws SQLException {
        final UserAccount u = newUser("Up", "Sert", 50);
        final UserAccount inserted = dao.upsert(u, List.of("firstName"));
        assertNotNull(inserted.getId());

        final UserAccount again = newUser("Up", "Sert-Updated", 51);
        final UserAccount updated = dao.upsert(again, List.of("firstName"));
        assertEquals(inserted.getId(), updated.getId());
        assertEquals("Sert-Updated", dao.getOrNull(inserted.getId()).getLastName());
        assertEquals(1, dao.count(Filters.eq("firstName", "Up")));
    }

    // batchUpsert partitions into inserts + updates (CrudDao L1283-1381 DB path).
    @Test
    public void testBatchUpsert() throws SQLException {
        final Long existingId = dao.insert(newUser("Keep", "Existing", 60));

        final List<UserAccount> batch = new ArrayList<>();
        final UserAccount toUpdate = newUser("Keep", "Updated", 61);
        batch.add(toUpdate);
        batch.add(newUser("Fresh1", "New", 22));
        batch.add(newUser("Fresh2", "New", 23));

        final List<UserAccount> result = dao.batchUpsert(batch, List.of("firstName"), 2);
        assertEquals(3, result.size());

        assertEquals(3, dao.count(Filters.eq("lastName", "New").or(Filters.eq("firstName", "Keep"))));
        assertEquals("Updated", dao.getOrNull(existingId).getLastName());
    }

    // batchUpsert with a COMPOSITE unique-prop key drives the multi-prop EntityId path
    // (CrudDao L1311-1334: entityIdExtractor + Filters.id2Cond batch query), distinct from the
    // single-prop path exercised by testBatchUpsert.
    @Test
    public void testBatchUpsert_MultiUniqueProps() throws SQLException {
        final Long existingId = dao.insert(newUser("Multi", "Key", 70));

        final List<UserAccount> batch = new ArrayList<>();
        batch.add(newUser("Multi", "Key", 71)); // matches existing on (firstName,lastName) -> update
        batch.add(newUser("Multi", "Other", 22)); // new
        batch.add(newUser("Solo", "Key", 23)); // new

        final List<UserAccount> result = dao.batchUpsert(batch, List.of("firstName", "lastName"), 2);
        assertEquals(3, result.size());

        // the existing row was updated in place (same id), not duplicated.
        assertEquals(71, dao.getOrNull(existingId).getAge());
        assertEquals(3, dao.count(Filters.eq("firstName", "Multi").or(Filters.eq("lastName", "Key"))));
    }

    // batchUpsert resolves each match name through the bean metadata (which also accepts a non-canonical
    // spelling such as "FIRSTNAME"). The multi-prop path always queried by the resolved property name, but the
    // single-prop lookup used the raw spelling and failed with "Column FIRSTNAME not found".
    @Test
    public void testBatchUpsert_SingleMatchPropUsesResolvedPropertyName() throws SQLException {
        final Long existingId = dao.insert(newUser("Resolved", "Before", 40));

        final List<UserAccount> result = dao.batchUpsert(Arrays.asList(newUser("Resolved", "After", 41), newUser("ResolvedNew", "New", 42)),
                List.of("FIRSTNAME"), 10);

        assertEquals(2, result.size());
        assertEquals("After", dao.getOrNull(existingId).getLastName());
        assertEquals(1, dao.count(Filters.eq("firstName", "Resolved")));
        assertEquals(1, dao.count(Filters.eq("firstName", "ResolvedNew")));
    }

    public interface UncheckedUserAccountCrudDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<UserAccount, Long, UncheckedUserAccountCrudDao> {
    }

    public interface UncheckedUserAccountDao extends com.landawn.abacus.jdbc.dao.UncheckedDao<UserAccount, UncheckedUserAccountDao> {
    }

    // upsert(T, matchPropNames) used to render the raw spelling into SQL: "FIRSTNAME" resolved the property value
    // but referenced a non-existent column. Covers Dao/CrudDao (inherited), UncheckedCrudDao and UncheckedDao on both
    // the update and the insert path; an unknown name is still rejected.
    @Test
    public void testUpsert_MatchPropNamesUseResolvedPropertyNames() throws SQLException {
        final UncheckedUserAccountCrudDao uncheckedCrudDao = JdbcUtil.createDao(UncheckedUserAccountCrudDao.class, ds);
        final UncheckedUserAccountDao uncheckedDao = JdbcUtil.createDao(UncheckedUserAccountDao.class, ds);

        final Long id1 = dao.insert(newUser("UpsName1", "Before", 40));
        final Long id2 = dao.insert(newUser("UpsName2", "Before", 41));
        final Long id3 = dao.insert(newUser("UpsName3", "Before", 42));

        dao.upsert(newUser("UpsName1", "After", 50), List.of("FIRSTNAME"));
        uncheckedCrudDao.upsert(newUser("UpsName2", "After", 51), List.of("first_name"));
        uncheckedDao.upsert(newUser("UpsName3", "After", 52), List.of("FirstName", "LASTNAME", "age"));

        assertEquals("After", dao.getOrNull(id1).getLastName());
        assertEquals("After", dao.getOrNull(id2).getLastName());
        // No row matched (UpsName3, After, 52), so a new row is inserted and the existing one is untouched.
        assertEquals("Before", dao.getOrNull(id3).getLastName());
        assertEquals(2, dao.count(Filters.eq("firstName", "UpsName3")));

        dao.upsert(newUser("UpsNameNew", "New", 60), List.of("FIRSTNAME"));
        assertEquals(1, dao.count(Filters.eq("firstName", "UpsNameNew")));

        assertThrows(IllegalArgumentException.class, () -> dao.upsert(newUser("UpsName1", "X", 1), List.of("noSuchProp")));
    }

    // batchUpsert de-duplicates lookup keys before splitting them into query batches: equal match
    // keys landing in different query batches previously returned the same database row more than
    // once, making the throwing merger report a spurious duplicate result (CrudDao de-dup comment).
    @Test
    public void testBatchUpsert_DuplicateMatchKeysAcrossQueryBatches() throws SQLException {
        final Long existingId = dao.insert(newUser("Dup", "Existing", 80));

        final List<UserAccount> batch = new ArrayList<>();
        batch.add(newUser("Dup", "First", 81));
        batch.add(newUser("Dup", "Second", 82));
        batch.add(newUser("Dup", "Third", 83));
        batch.add(newUser("Other", "New", 30));

        // batchSize=2 splits the four (pre-dedup) keys into two query batches that share the "Dup" key.
        final List<UserAccount> result = assertDoesNotThrow(() -> dao.batchUpsert(batch, List.of("firstName"), 2));
        assertEquals(4, result.size());

        // Still exactly one "Dup" row: the three duplicate-key entities all updated the same existing row.
        assertEquals(1, dao.count(Filters.eq("firstName", "Dup")));
        assertEquals(existingId, dao.list(Filters.eq("firstName", "Dup")).get(0).getId());
    }

    // Regression: batchUpsert inserts the new entities and then updates the matched ones in one transaction, and
    // batchInsert writes the generated IDs onto the new entities immediately. When the update then failed, the rollback
    // discarded the inserted rows but those entities kept the IDs of rows that no longer existed (so a retry inserted
    // them with those IDs as explicit values). Covers CrudDao and the UncheckedCrudDao delegation.
    @Test
    public void testBatchUpsert_FailedUpdateDoesNotLeaveRolledBackIdsOnInsertedEntities() throws SQLException {
        final Long existingId = dao.insert(newUser("UpsertKeep", "Before", 40));
        final String tooLongLastName = "x".repeat(65); // last_name is VARCHAR(64)

        final UserAccount fresh = newUser("UpsertFresh", "New", 41);
        assertThrows(SQLException.class, () -> dao.batchUpsert(List.of(fresh, newUser("UpsertKeep", tooLongLastName, 42)), List.of("firstName"), 10));

        assertEquals(null, fresh.getId(), "an ID of a rolled-back row must not be written back");
        assertEquals(0, dao.count(Filters.eq("firstName", "UpsertFresh")));
        assertEquals("Before", dao.getOrNull(existingId).getLastName());

        final UncheckedUserAccountCrudDao uncheckedCrudDao = JdbcUtil.createDao(UncheckedUserAccountCrudDao.class, ds);
        final UserAccount uncheckedFresh = newUser("UpsertFresh", "New", 43);
        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> uncheckedCrudDao.batchUpsert(List.of(uncheckedFresh, newUser("UpsertKeep", tooLongLastName, 44)), List.of("firstName"), 10));

        assertEquals(null, uncheckedFresh.getId(), "an ID of a rolled-back row must not be written back");
        assertEquals(0, dao.count(Filters.eq("firstName", "UpsertFresh")));

        // The restored entity can be upserted again once the conflicting update is fixed.
        final List<UserAccount> result = dao.batchUpsert(List.of(fresh, newUser("UpsertKeep", "After", 45)), List.of("firstName"), 10);
        assertEquals(2, result.size());
        assertNotNull(fresh.getId());
        assertEquals("UpsertFresh", dao.getOrNull(fresh.getId()).getFirstName());
        assertEquals("After", dao.getOrNull(existingId).getLastName());
    }

    // Joined to the caller's transaction, the failed upsert marks that transaction rollback-only, so the inserted rows are
    // discarded with it and the IDs are restored as well.
    @Test
    public void testBatchUpsert_FailureInsideOuterTransactionRestoresInsertedIds() throws SQLException {
        dao.insert(newUser("UpsertKeep", "Before", 40));
        final UserAccount fresh = newUser("UpsertFresh", "New", 41);
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            assertThrows(SQLException.class, () -> dao.batchUpsert(List.of(fresh, newUser("UpsertKeep", "x".repeat(65), 42)), List.of("firstName"), 10));
            assertEquals(null, fresh.getId(), "an ID of a row that will be rolled back must not be written back");
        } finally {
            tran.rollbackIfNotCommitted();
        }

        assertEquals(0, dao.count(Filters.eq("firstName", "UpsertFresh")));
    }

    // Outside any transaction, a mixed batchUpsert (inserts and updates) runs in a transaction of its own. When the update
    // fails, that transaction rolls back and batchInsert, which registered the pre-insert IDs with it, puts them back:
    // batchUpsert no longer restores them itself, so the end-to-end path is pinned here for both DAO twins, with a
    // single-row and a multi-row insert part (the two batchInsert branches).
    @Test
    public void testBatchUpsert_OwnTransactionFailureRestoresInsertedIds() throws SQLException {
        final Long existingId = dao.insert(newUser("UpsertKeep", "Before", 40));
        final UncheckedUserAccountCrudDao uncheckedDao = JdbcUtil.createDao(UncheckedUserAccountCrudDao.class, ds);

        for (final int freshCount : new int[] { 1, 2 }) {
            final List<UserAccount> fresh = new ArrayList<>();

            for (int i = 0; i < freshCount; i++) {
                fresh.add(newUser("UpsertFresh" + i, "New", 41 + i));
            }

            final List<UserAccount> batch = new ArrayList<>(fresh);
            batch.add(newUser("UpsertKeep", "x".repeat(65), 50));

            assertThrows(SQLException.class, () -> dao.batchUpsert(batch, List.of("firstName"), 10));
            assertInsertedIdsRestoredAndRowsAbsent(fresh, existingId);

            final List<UserAccount> uncheckedBatch = new ArrayList<>(fresh);
            uncheckedBatch.add(newUser("UpsertKeep", "x".repeat(65), 50));

            assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> uncheckedDao.batchUpsert(uncheckedBatch, List.of("firstName"), 10));
            assertInsertedIdsRestoredAndRowsAbsent(fresh, existingId);
        }
    }

    private void assertInsertedIdsRestoredAndRowsAbsent(final List<UserAccount> fresh, final Long existingId) throws SQLException {
        for (final UserAccount account : fresh) {
            assertNull(account.getId(), "the ID of a row that was rolled back must be put back");
        }

        assertEquals(0, dao.count(Filters.eq("lastName", "New")));
        assertEquals("Before", dao.getOrNull(existingId).getLastName());
    }

    // SqlTransaction.commit() rethrows an unchecked failure from resetting/releasing the connection after the rows were
    // committed; the generated IDs of those committed rows must then be kept, not restored. (Also passes on pass9-baseline,
    // which never restored IDs.)
    @Test
    public void testBatchUpsert_ConnectionCleanupFailureAfterCommitKeepsInsertedIds() throws SQLException {
        final Long existingId = dao.insert(newUser("UpsertKeep", "Before", 40));
        final java.util.concurrent.atomic.AtomicBoolean failNextAutoCommitReset = new java.util.concurrent.atomic.AtomicBoolean();
        final DataSource cleanupFailingDs = org.mockito.Mockito.mock(DataSource.class, org.mockito.AdditionalAnswers.delegatesTo(ds));

        org.mockito.Mockito.doAnswer(dsInvocation -> {
            final Connection conn = ds.getConnection();
            final Connection failingConn = org.mockito.Mockito.mock(Connection.class, org.mockito.AdditionalAnswers.delegatesTo(conn));

            org.mockito.Mockito.doAnswer(invocation -> {
                conn.commit();
                failNextAutoCommitReset.set(true);
                return null;
            }).when(failingConn).commit();

            org.mockito.Mockito.doAnswer(invocation -> {
                final boolean autoCommit = invocation.getArgument(0);

                if (autoCommit && failNextAutoCommitReset.getAndSet(false)) {
                    throw new IllegalStateException("connection cleanup failed after commit");
                }

                conn.setAutoCommit(autoCommit);
                return null;
            }).when(failingConn).setAutoCommit(org.mockito.ArgumentMatchers.anyBoolean());

            return failingConn;
        }).when(cleanupFailingDs).getConnection();

        final UserAccountDao cleanupFailingDao = JdbcUtil.createDao(UserAccountDao.class, cleanupFailingDs);
        final UserAccount fresh = newUser("UpsertFresh", "New", 41);

        assertThrows(IllegalStateException.class,
                () -> cleanupFailingDao.batchUpsert(List.of(fresh, newUser("UpsertKeep", "After", 42)), List.of("firstName"), 10));

        assertNotNull(fresh.getId(), "the rows were committed, so the generated ID must be kept");
        assertEquals("UpsertFresh", dao.getOrNull(fresh.getId()).getFirstName());
        assertEquals("After", dao.getOrNull(existingId).getLastName());
    }

    // A @Query(batch = true) INSERT of entities ran its transaction like the built-in batchInsert but rethrew a failure of the
    // connection cleanup after the commit went through before writing the generated keys back: two committed rows left both
    // entity IDs null, so a retry would duplicate them. The keys are written back before the failure is rethrown now.
    @Test
    public void testCustomBatchInsert_ConnectionCleanupFailureAfterCommitKeepsInsertedIds() throws SQLException {
        final DataSource cleanupFailingDs = newCleanupFailingAfterCommitDataSource();
        final CrossTableInsertDao cleanupFailingDao = JdbcUtil.createDao(CrossTableInsertDao.class, cleanupFailingDs);
        final UncheckedCrossTableInsertDao uncheckedCleanupFailingDao = JdbcUtil.createDao(UncheckedCrossTableInsertDao.class, cleanupFailingDs);
        final UserAccount first = newUser("CustomBatchKeep", "One", 51);
        final UserAccount second = newUser("CustomBatchKeep", "Two", 52);
        final UserAccount third = newUser("CustomBatchKeep", "Three", 53);
        final UserAccount fourth = newUser("CustomBatchKeep", "Four", 54);

        assertThrows(IllegalStateException.class, () -> cleanupFailingDao.batchInsertAccountsWildcard(List.of(first, second)));
        assertThrows(IllegalStateException.class, () -> uncheckedCleanupFailingDao.batchInsertAccountsWildcard(List.of(third, fourth)));

        for (final UserAccount account : List.of(first, second, third, fourth)) {
            assertNotNull(account.getId(), "the rows were committed, so the generated ID must be kept");
        }

        assertEquals("One", dao.getOrNull(first.getId()).getLastName());
        assertEquals("Two", dao.getOrNull(second.getId()).getLastName());
        assertEquals("Three", dao.getOrNull(third.getId()).getLastName());
        assertEquals("Four", dao.getOrNull(fourth.getId()).getLastName());
        assertEquals(4, dao.count(Filters.eq("firstName", "CustomBatchKeep")));
    }

    @Table("user_account")
    @Id("id")
    public static class RejectingAccount {
        private String firstName = "RejectKey";

        public Long getId() {
            return null;
        }

        public void setId(final Long id) {
            throw new IllegalArgumentException("key assignment failed");
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }
    }

    public interface RejectingAccountDao extends CrudDao<RejectingAccount, Long, RejectingAccountDao> {
        @Query(value = "INSERT INTO user_account (first_name) VALUES (:firstName)", batch = true)
        void insertAccounts(List<RejectingAccount> accounts) throws SQLException;
    }

    @Test
    void postCommitCleanupFailureRemainsPrimaryWhenAssigningKeysAlsoFails() throws SQLException {
        final RejectingAccountDao failing = JdbcUtil.createDao(RejectingAccountDao.class, newCleanupFailingAfterCommitDataSource());
        final IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> failing.insertAccounts(List.of(new RejectingAccount(), new RejectingAccount())));
        assertEquals("connection cleanup failed after commit", failure.getMessage());
        assertEquals(1, failure.getSuppressed().length);
        Throwable cause = failure.getSuppressed()[0];
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals("key assignment failed", cause.getMessage());
        assertEquals(2, dao.count(Filters.eq("firstName", "RejectKey")));
    }

    public interface UncheckedCrossTableInsertDao extends UncheckedCrudDao<UserAccount, Long, UncheckedCrossTableInsertDao> {
        @Query(value = "INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)", batch = true)
        void batchInsertAccountsWildcard(Collection<? extends UserAccount> accounts);

        // One-parameter SQL: NamedQuery binds a null row as a single NULL, so a null row that escapes the entity-batch check is inserted.
        @Query(value = "INSERT INTO user_account (first_name) VALUES (:firstName)", batch = true)
        void batchInsertFirstNames(Collection<? extends UserAccount> accounts);

        @Query(value = "INSERT INTO user_account (first_name) VALUES (:firstName)", batch = true)
        void batchInsertFirstNamesTyped(List<UserAccount> accounts);

        @Query(value = "INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)", batch = true)
        void batchInsertSerializableAccounts(Collection<? extends java.io.Serializable> accounts);

        @Query("INSERT INTO dao_it_audit_note (note) VALUES (:note)")
        void insertAuditNoteMap(Map<String, Object> note);

        @Query(value = "INSERT INTO dao_it_audit_note (note) VALUES (:note)", batch = true)
        void batchInsertAuditNoteMaps(Collection<? extends Map<String, Object>> notes);
    }

    /** An entity subclass implementing an interface the entity class itself does not implement. */
    public static class SerializableUserAccount extends UserAccount implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
    }

    // A @Query(batch = true) INSERT decided whether its rows were DAO entities from the FIRST row, so an entity batch whose
    // first row was null passed for a non-entity batch: with a one-parameter SQL the null row was inserted as an all-null row
    // and the real entities never received their generated keys (with more parameters it failed inside NamedQuery, after the
    // transaction had begun), while the same batch with the null row last was rejected up front. The decision is made from
    // the declared element type or the first non-null row now, and every row is validated before anything runs.
    @Test
    public void testCustomBatchInsert_LeadingNullEntityRowIsRejectedBeforeAnythingRuns() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);
        final UncheckedCrossTableInsertDao uncheckedCrossDao = JdbcUtil.createDao(UncheckedCrossTableInsertDao.class, ds);
        final int rowsBefore = countUserAccounts();
        final UserAccount checkedAccount = newUser("LeadingNull", "Checked", 61);
        final UserAccount uncheckedAccount = newUser("LeadingNull", "Unchecked", 62);

        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNames(Arrays.asList(null, checkedAccount)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNames(Arrays.asList(null, uncheckedAccount)));
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertAccountsWildcard(Arrays.asList(null, checkedAccount)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertAccountsWildcard(Arrays.asList(null, uncheckedAccount)));
        // The null row last is still rejected.
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNames(Arrays.asList(checkedAccount, null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNames(Arrays.asList(uncheckedAccount, null)));
        // An all-null batch of a method whose declared element type is the DAO entity is an entity batch too.
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNamesTyped(Arrays.asList((UserAccount) null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNamesTyped(Arrays.asList((UserAccount) null)));
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNamesTyped(Arrays.asList(null, null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNamesTyped(Arrays.asList(null, null)));
        // A wildcard-bounded element type (Collection<? extends UserAccount>) declares an entity batch as well: all-null rows were
        // neither recognised by declaration nor by a non-null row, and were inserted.
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNames(Arrays.asList((UserAccount) null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNames(Arrays.asList((UserAccount) null)));
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertFirstNames(Arrays.asList(null, null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertFirstNames(Arrays.asList(null, null)));
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertAccountsWildcard(Arrays.asList(null, null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertAccountsWildcard(Arrays.asList(null, null)));

        assertNull(checkedAccount.getId());
        assertNull(uncheckedAccount.getId());
        assertEquals(rowsBefore, countUserAccounts(), "neither a real row nor an all-null row was inserted");

        // The same methods still write the generated keys back onto a batch without null rows.
        final UserAccount checkedSecond = newUser("LeadingNull", "Checked2", 63);
        final UserAccount uncheckedSecond = newUser("LeadingNull", "Unchecked2", 64);
        crossDao.batchInsertFirstNames(List.of(checkedAccount, checkedSecond));
        uncheckedCrossDao.batchInsertFirstNamesTyped(List.of(uncheckedAccount, uncheckedSecond));

        for (final UserAccount account : List.of(checkedAccount, checkedSecond, uncheckedAccount, uncheckedSecond)) {
            assertNotNull(account.getId(), account.getLastName());
            assertEquals("LeadingNull", dao.getOrNull(account.getId()).getFirstName());
        }

        assertEquals(rowsBefore + 4, countUserAccounts());
    }

    // A non-entity batch (Map rows) with a leading null row keeps its behaviour: the null row is bound as a single NULL
    // parameter (one-parameter SQL) and inserted, not rejected.
    // An element type bound to an interface the entity class does not implement (Collection<? extends Serializable>) was taken
    // as excluding the entity, so a void batch INSERT requested no generated keys and entity SUBCLASS rows implementing the
    // interface committed with null IDs. A subclass of a non-final entity class may implement any interface: the keys are
    // requested and written back. (A bare interface parameter of a named query is rejected at DAO creation, so only the batch
    // form can carry such rows.)
    @Test
    public void testCustomInsert_InterfaceBoundSatisfiedByAnEntitySubclass_WritesTheGeneratedIdBack() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);
        final UncheckedCrossTableInsertDao uncheckedCrossDao = JdbcUtil.createDao(UncheckedCrossTableInsertDao.class, ds);
        final SerializableUserAccount first = newSerializableUser("IfaceBound", "One", 63);
        final SerializableUserAccount second = newSerializableUser("IfaceBound", "Two", 64);
        final SerializableUserAccount uncheckedFirst = newSerializableUser("IfaceBound", "UOne", 65);
        final SerializableUserAccount uncheckedSecond = newSerializableUser("IfaceBound", "UTwo", 66);

        crossDao.batchInsertSerializableAccounts(List.of(first, second));
        uncheckedCrossDao.batchInsertSerializableAccounts(List.of(uncheckedFirst, uncheckedSecond));

        for (final UserAccount account : List.of(first, second, uncheckedFirst, uncheckedSecond)) {
            assertNotNull(account.getId(), "the row was committed, so the generated ID must be written back: " + account.getLastName());
            assertEquals(account.getLastName(), dao.getOrNull(account.getId()).getLastName());
        }

        assertEquals(4, dao.count(Filters.eq("firstName", "IfaceBound")));
        // A null row of such a batch is still rejected before anything runs.
        assertThrows(IllegalArgumentException.class, () -> crossDao.batchInsertSerializableAccounts(Arrays.asList(first, null)));
        assertThrows(IllegalArgumentException.class, () -> uncheckedCrossDao.batchInsertSerializableAccounts(Arrays.asList(null, uncheckedFirst)));
        assertEquals(4, dao.count(Filters.eq("firstName", "IfaceBound")));
    }

    // Map rows are bound as maps and never written back to, so a Map parameter or a Map-bounded element type is a non-entity
    // argument: counting Map as "an interface an entity subclass may implement" made these void INSERTs into a table without
    // the entity's id column request that column as a generated key ("Column id not found" on H2).
    @Test
    public void testCustomVoidInsert_MapRowsIntoAnotherTableRequestNoGeneratedKeys() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);
        final UncheckedCrossTableInsertDao uncheckedCrossDao = JdbcUtil.createDao(UncheckedCrossTableInsertDao.class, ds);
        final List<Map<String, Object>> rows = List.of(Map.of("note", "map-batch-1"), Map.of("note", "map-batch-2"));

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS dao_it_audit_note (note VARCHAR(64))");
            st.execute("DELETE FROM dao_it_audit_note");
        }

        try {
            crossDao.insertAuditNoteMap(Map.of("note", "map-single"));
            uncheckedCrossDao.insertAuditNoteMap(Map.of("note", "map-usingle"));
            crossDao.batchInsertAuditNoteMaps(rows);
            uncheckedCrossDao.batchInsertAuditNoteMaps(rows);

            assertEquals(6, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_audit_note").queryForInt().orElseThrow());

            // classOf has no class for a generic array type: counted as a possible entity, this void INSERT requested the
            // entity's key columns ("Column id not found" on H2); the erased Object[] is a non-entity argument.
            crossDao.insertAuditNoteArray(new String[] { "array-single" });
            assertEquals(7, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_audit_note").queryForInt().orElseThrow());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS dao_it_audit_note");
            }
        }
    }

    private static SerializableUserAccount newSerializableUser(final String firstName, final String lastName, final int age) {
        final SerializableUserAccount account = new SerializableUserAccount();
        account.setFirstName(firstName);
        account.setLastName(lastName);
        account.setAge(age);
        account.setActive(true);
        return account;
    }

    // A null or empty batch collection executes no statement (@Query#batch()): classifying the batch iterated it before that
    // branch, so a null collection threw a NullPointerException for typed and wildcard entity batches alike.
    @Test
    public void testCustomBatchInsert_NullOrEmptyBatchIsANoOp() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);
        final UncheckedCrossTableInsertDao uncheckedCrossDao = JdbcUtil.createDao(UncheckedCrossTableInsertDao.class, ds);
        final long before = dao.count(Filters.expr("1 = 1"));

        crossDao.batchInsertFirstNames(null);
        crossDao.batchInsertFirstNames(List.of());
        crossDao.batchInsertFirstNamesTyped(null);
        crossDao.batchInsertFirstNamesTyped(List.of());
        crossDao.batchInsertAccountsWildcard(null);
        uncheckedCrossDao.batchInsertFirstNames(null);
        uncheckedCrossDao.batchInsertFirstNames(List.of());
        uncheckedCrossDao.batchInsertFirstNamesTyped(null);
        uncheckedCrossDao.batchInsertAccountsWildcard(List.of());

        assertEquals(before, dao.count(Filters.expr("1 = 1")));
    }

    @Test
    public void testCustomBatchInsert_NonEntityBatchWithLeadingNullRowIsStillInserted() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS dao_it_audit_note (note VARCHAR(64))");
            st.execute("DELETE FROM dao_it_audit_note");
        }

        try {
            crossDao.batchInsertAuditNotes(Arrays.asList(null, Map.of("note", "after-null")));

            assertEquals(2, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_audit_note").queryForInt().orElseThrow());
            assertEquals(1, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_audit_note WHERE note IS NULL").queryForInt().orElseThrow());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS dao_it_audit_note");
            }
        }
    }

    private int countUserAccounts() throws SQLException {
        return JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM user_account").queryForInt().orElseThrow();
    }

    // A DataSource whose connections commit and then fail (IllegalStateException) when auto-commit is restored afterwards,
    // which is how SqlTransaction.commit() throws after the commit went through.
    private DataSource newCleanupFailingAfterCommitDataSource() throws SQLException {
        final java.util.concurrent.atomic.AtomicBoolean failNextAutoCommitReset = new java.util.concurrent.atomic.AtomicBoolean();
        final DataSource cleanupFailingDs = org.mockito.Mockito.mock(DataSource.class, org.mockito.AdditionalAnswers.delegatesTo(ds));

        org.mockito.Mockito.doAnswer(dsInvocation -> {
            final Connection conn = ds.getConnection();
            final Connection failingConn = org.mockito.Mockito.mock(Connection.class, org.mockito.AdditionalAnswers.delegatesTo(conn));

            org.mockito.Mockito.doAnswer(invocation -> {
                conn.commit();
                failNextAutoCommitReset.set(true);
                return null;
            }).when(failingConn).commit();

            org.mockito.Mockito.doAnswer(invocation -> {
                final boolean autoCommit = invocation.getArgument(0);

                if (autoCommit && failNextAutoCommitReset.getAndSet(false)) {
                    throw new IllegalStateException("connection cleanup failed after commit");
                }

                conn.setAutoCommit(autoCommit);
                return null;
            }).when(failingConn).setAutoCommit(org.mockito.ArgumentMatchers.anyBoolean());

            return failingConn;
        }).when(cleanupFailingDs).getConnection();

        return cleanupFailingDs;
    }

    // getOrNull with an unknown id returns null and exists is false (no-row branch).
    @Test
    public void testGet_UnknownId_ReturnsNull() throws SQLException {
        assertEquals(null, dao.getOrNull(123456789L));
        assertFalse(dao.exists(123456789L));
    }

    // A malformed DAO interface is rejected at creation time.
    @Test
    public void testCreateDao_InvalidEntityId_Throws() {
        assertThrows(Exception.class, () -> JdbcUtil.createDao(NoIdBadDao.class, ds).insert(new NoIdBad()));
    }

    // A custom @Query UPDATE method declared with a WRAPPER return type (Integer/Long/Boolean) must dispatch into
    // the update path at QueryOperation.DEFAULT. Regression: DaoImpl#isUpdateReturnType used to be primitive-only, so
    // wrapper returns silently fell through to "Unsupported sql annotation", even though the error message and
    // the result converter both explicitly advertised wrapper support.
    public interface WrapperReturnDao extends CrudDao<UserAccount, Long, WrapperReturnDao> {
        @Query("UPDATE user_account SET age = ? WHERE id = ?")
        Integer bumpAgeReturnInteger(int newAge, long id) throws SQLException;

        @Query("UPDATE user_account SET age = ? WHERE id = ?")
        Long bumpAgeReturnLong(int newAge, long id) throws SQLException;

        @Query("UPDATE user_account SET age = ? WHERE id = ?")
        Boolean bumpAgeReturnBoolean(int newAge, long id) throws SQLException;
    }

    @Test
    public void testCustomQuery_WrapperReturnTypes_DispatchToUpdatePath() throws SQLException {
        final WrapperReturnDao wrapDao = JdbcUtil.createDao(WrapperReturnDao.class, ds);
        final Long id = dao.insert(newUser("Wrap", "Return", 10));

        // Integer return — receives row-affected count converted via Numbers::toIntExact.
        final Integer intResult = wrapDao.bumpAgeReturnInteger(11, id);
        assertNotNull(intResult);
        assertEquals(Integer.valueOf(1), intResult);
        assertEquals(11, dao.getOrNull(id).getAge());

        // Long return — receives the raw long count.
        final Long longResult = wrapDao.bumpAgeReturnLong(12, id);
        assertNotNull(longResult);
        assertEquals(Long.valueOf(1L), longResult);
        assertEquals(12, dao.getOrNull(id).getAge());

        // Boolean return — receives true when at least one row was affected.
        final Boolean boolResult = wrapDao.bumpAgeReturnBoolean(13, id);
        assertNotNull(boolResult);
        assertTrue(boolResult);
        assertEquals(13, dao.getOrNull(id).getAge());

        // And the false branch: an UPDATE that affects zero rows must return Boolean.FALSE, not throw.
        final Boolean noMatch = wrapDao.bumpAgeReturnBoolean(99, 999999L);
        assertNotNull(noMatch);
        assertFalse(noMatch);
    }

    public static class NoIdBad {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface NoIdBadDao extends CrudDao<NoIdBad, Long, NoIdBadDao> {
    }

    // Regression: the @Transactional + @SqlLogEnabled/@PerfLog wrapper used to call
    // JdbcUtil.beginTransaction BEFORE entering the try-block that restores SQL-log and perf-log
    // thread-locals. If beginTransaction itself threw (e.g., the DataSource went down between the
    // SqlLog mutation and the connection acquisition), the thread-locals were never restored,
    // leaking the annotation's settings into all subsequent calls on the same thread.
    public interface TxLeakDao extends CrudDao<UserAccount, Long, TxLeakDao> {
        @com.landawn.abacus.jdbc.annotation.Transactional
        @com.landawn.abacus.jdbc.annotation.SqlLogEnabled(value = true, maxSqlLogLength = 4242)
        @com.landawn.abacus.jdbc.annotation.PerfLog(sqlPerfLogThresholdMillis = 7777L, daoMethodPerfLogThresholdMillis = 8888L)
        @Query("SELECT COUNT(*) FROM user_account")
        long countWithTx() throws SQLException;
    }

    @Test
    public void testTransactionalSqlLogState_RestoredOnBeginTransactionFailure() throws Exception {
        // Use a dedicated H2 datasource for this test so closing it doesn't disturb the shared one.
        final DataSource scratchDs = JdbcUtil.createHikariDataSource("jdbc:h2:mem:daoimpl_txleak;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection conn = scratchDs.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS user_account (" + "id BIGINT AUTO_INCREMENT PRIMARY KEY, " + "first_name VARCHAR(64), "
                    + "last_name VARCHAR(64), " + "age INT, " + "active BOOLEAN)");
        }

        final TxLeakDao txDao = JdbcUtil.createDao(TxLeakDao.class, scratchDs);

        // Snapshot the thread-local SQL-log + perf-log state before the failed call.
        final boolean priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
        final long priorMinPerfLog = JdbcUtil.getSqlPerfLogThresholdMillis();

        // Closing the Hikari pool makes beginTransaction's getConnection() throw, simulating a
        // mid-method DataSource failure that occurs after the @SqlLogEnabled/@PerfLog wrapper has
        // already mutated the thread-locals.
        ((com.zaxxer.hikari.HikariDataSource) scratchDs).close();

        assertThrows(Exception.class, txDao::countWithTx);

        // The fix: even though beginTransaction threw, the wrapper's finally block must have
        // restored both thread-locals.
        assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled(), "SQL log thread-local must be restored after beginTransaction failure");
        assertEquals(priorMinPerfLog, JdbcUtil.getSqlPerfLogThresholdMillis(), "Perf log thread-local must be restored after beginTransaction failure");
    }

    // Many-to-many @JoinedBy fixtures (UserRoleUserEntity/RoleLookupEntity/UserRoleLink) are the
    // package-level classes declared in JoinInfoTest: the intermediate entity must be a top-level class
    // in the entity's package.
    public interface UserRoleUserDao extends com.landawn.abacus.jdbc.dao.UncheckedDao<UserRoleUserEntity, UserRoleUserDao>,
            com.landawn.abacus.jdbc.dao.UncheckedJoinEntityHelper<UserRoleUserEntity, UserRoleUserDao> {
    }

    // Regression: the batch (more than one source entity) many-to-many load grouped the joined rows by the
    // RAW JDBC value of the intermediate table's key column (rs.getObject), while the source entities are
    // matched by their typed Java property value. With a column whose JDBC type differs from the property
    // type (INT column -> Integer vs long property -> Long; Oracle NUMBER -> BigDecimal), no key ever
    // matched and every source entity silently received an empty collection.
    @Test
    public void testLoadJoinEntities_ManyToManyBatch_KeyColumnTypeDiffersFromPropertyType() throws Exception {
        final DataSource scratchDs = JdbcUtil.createHikariDataSource("jdbc:h2:mem:daoimpl_m2m", "sa", "");

        try {
            try (Connection conn = scratchDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE user_role_user_entity (user_id INT PRIMARY KEY)");
                st.execute("CREATE TABLE role_lookup_entity (role_id INT PRIMARY KEY, name VARCHAR(32))");
                st.execute("CREATE TABLE user_role_link (user_id INT, role_id INT)");
                st.execute("INSERT INTO user_role_user_entity VALUES (1), (2), (3)");
                st.execute("INSERT INTO role_lookup_entity VALUES (10, 'admin'), (20, 'dev')");
                st.execute("INSERT INTO user_role_link VALUES (1, 10), (1, 20), (2, 20)");
            }

            final UserRoleUserDao userDao = JdbcUtil.createDao(UserRoleUserDao.class, scratchDs);
            final List<UserRoleUserEntity> users = new ArrayList<>();

            for (final long userId : new long[] { 1, 2, 3, 3 }) {
                final UserRoleUserEntity user = new UserRoleUserEntity();
                user.setUserId(userId);
                user.setRoles(new ArrayList<>(List.of(new RoleLookupEntity())));
                users.add(user);
            }

            userDao.loadJoinEntities(users, "roles", null);

            assertEquals(2, users.get(0).getRoles().size());
            assertEquals(1, users.get(1).getRoles().size());
            assertEquals("dev", users.get(1).getRoles().get(0).getName());
            assertTrue(users.get(2).getRoles().isEmpty());
            assertTrue(users.get(3).getRoles().isEmpty());
            users.get(2).getRoles().add(new RoleLookupEntity());
            assertTrue(users.get(3).getRoles().isEmpty());

            // The single-entity path must agree with the batch path.
            final UserRoleUserEntity single = new UserRoleUserEntity();
            single.setUserId(1);
            userDao.loadJoinEntities(single, "roles", null);
            assertEquals(2, single.getRoles().size());
        } finally {
            ((com.zaxxer.hikari.HikariDataSource) scratchDs).close();
        }
    }

    // CrudDao queryFor* single-column-by-id family: each typed accessor drives a distinct generated
    // builder branch in DaoImpl.
    @Test
    public void testQueryForById_TypedAccessors() throws SQLException {
        final Long id = dao.insert(newUser("Quinn", "Probe", 7));

        assertEquals(OptionalBoolean.of(true), dao.queryForBoolean("active", id));
        assertEquals(OptionalByte.of((byte) 7), dao.queryForByte("age", id));
        assertEquals(OptionalShort.of((short) 7), dao.queryForShort("age", id));
        assertEquals(OptionalInt.of(7), dao.queryForInt("age", id));
        assertEquals(OptionalLong.of(id), dao.queryForLong("id", id));
        assertEquals(7.0f, dao.queryForFloat("age", id).orElseThrow(), 0.0001f);
        assertEquals(7.0, dao.queryForDouble("age", id).orElseThrow(), 0.0001);
        assertEquals(Nullable.of("Quinn"), dao.queryForString("firstName", id));
        assertEquals(Integer.valueOf(7), dao.queryForSingleValue("age", id, Integer.class).orElseNull());
        assertEquals(Integer.valueOf(7), dao.queryForSingleNonNull("age", id, Integer.class).orElseThrow());
        assertEquals(Integer.valueOf(7), dao.queryForUniqueValue("age", id, Integer.class).orElseNull());
        assertEquals(Integer.valueOf(7), dao.queryForUniqueNonNull("age", id, Integer.class).orElseThrow());
    }

    // Pins the queryForSingleValue/queryForUniqueValue Javadoc: SQL NULL is present-but-null for a wrapper target type,
    // but a primitive target type maps it to the primitive default (still present).
    @Test
    public void testQueryForValue_SqlNull_PrimitiveTargetTypeYieldsDefault() throws SQLException {
        final Long id = dao.insert(newUser("NullAge", "Probe", 5));
        dao.prepareQuery("UPDATE user_account SET age = NULL WHERE id = ?").setLong(1, id).update();

        assertEquals(Nullable.of(0), dao.queryForSingleValue("age", id, int.class));
        assertEquals(Nullable.of(0), dao.queryForUniqueValue("age", id, int.class));
        assertEquals(Nullable.of(0), dao.queryForSingleValue("age", Filters.eq("id", id), int.class));
        assertEquals(Nullable.of(0), dao.queryForUniqueValue("age", Filters.eq("id", id), int.class));

        assertEquals(Nullable.of((Integer) null), dao.queryForSingleValue("age", id, Integer.class));
        assertEquals(Nullable.of((Integer) null), dao.queryForUniqueValue("age", id, Integer.class));
        assertEquals(Nullable.of((Integer) null), dao.queryForSingleValue("age", Filters.eq("id", id), Integer.class));
        assertEquals(Nullable.of((Integer) null), dao.queryForUniqueValue("age", Filters.eq("id", id), Integer.class));

        assertFalse(dao.queryForSingleValue("age", Filters.eq("id", -1L), int.class).isPresent());
    }

    // Dao queryFor* single-column-by-Condition family.
    @Test
    public void testQueryForByCondition_TypedAccessors() throws SQLException {
        final Long id = dao.insert(newUser("Cara", "Cond", 9));

        assertEquals(OptionalBoolean.of(true), dao.queryForBoolean("active", Filters.eq("id", id)));
        assertEquals(OptionalByte.of((byte) 9), dao.queryForByte("age", Filters.eq("id", id)));
        assertEquals(OptionalShort.of((short) 9), dao.queryForShort("age", Filters.eq("id", id)));
        assertEquals(OptionalInt.of(9), dao.queryForInt("age", Filters.eq("id", id)));
        assertEquals(OptionalLong.of(id), dao.queryForLong("id", Filters.eq("id", id)));
        assertEquals(9.0f, dao.queryForFloat("age", Filters.eq("id", id)).orElseThrow(), 0.0001f);
        assertEquals(9.0, dao.queryForDouble("age", Filters.eq("id", id)).orElseThrow(), 0.0001);
        assertEquals(Nullable.of("Cara"), dao.queryForString("firstName", Filters.eq("id", id)));
        assertEquals(Integer.valueOf(9), dao.queryForSingleValue("age", Filters.eq("id", id), Integer.class).orElseNull());
        assertEquals(Integer.valueOf(9), dao.queryForSingleNonNull("age", Filters.eq("id", id), Integer.class).orElseThrow());
        assertEquals(Integer.valueOf(9), dao.queryForUniqueValue("age", Filters.eq("id", id), Integer.class).orElseNull());
        assertEquals(Integer.valueOf(9), dao.queryForUniqueNonNull("age", Filters.eq("id", id), Integer.class).orElseThrow());
    }

    // findFirst / findOnlyOne overloads (Condition, selectPropNames, RowMapper, BiRowMapper).
    @Test
    public void testFindFirstAndFindOnlyOne_Variants() throws SQLException {
        final Long id = dao.insert(newUser("Fin", "Only", 12));

        assertTrue(dao.findFirst(Filters.eq("id", id)).isPresent());
        assertEquals("Fin", dao.findFirst(Filters.eq("id", id), (Jdbc.RowMapper<String>) rs -> rs.getString("first_name")).orElse(null));
        assertEquals("Fin", dao.findFirst(Filters.eq("id", id), (Jdbc.BiRowMapper<String>) (rs, cols) -> rs.getString("first_name")).orElse(null));
        assertEquals("Fin", dao.findFirst(List.of("firstName"), Filters.eq("id", id)).map(UserAccount::getFirstName).orElse(null));

        assertTrue(dao.findOnlyOne(Filters.eq("id", id)).isPresent());
        assertEquals("Fin", dao.findOnlyOne(Filters.eq("id", id), (Jdbc.RowMapper<String>) rs -> rs.getString("first_name")).orElse(null));
        assertEquals("Fin", dao.findOnlyOne(List.of("firstName"), Filters.eq("id", id)).map(UserAccount::getFirstName).orElse(null));
    }

    // list / stream overloads (Condition, selectPropNames, single-prop, RowMapper, BiRowMapper).
    @Test
    public void testListAndStream_Variants() throws SQLException {
        dao.insert(newUser("L1", "Grp", 20));
        dao.insert(newUser("L2", "Grp", 21));

        assertEquals(2, dao.list(Filters.eq("lastName", "Grp")).size());
        assertEquals(2, dao.list(Filters.eq("lastName", "Grp"), (Jdbc.RowMapper<String>) rs -> rs.getString("first_name")).size());
        assertEquals(2, dao.list(Filters.eq("lastName", "Grp"), (Jdbc.BiRowMapper<String>) (rs, cols) -> rs.getString("first_name")).size());
        assertEquals(2, dao.list(List.of("firstName"), Filters.eq("lastName", "Grp")).size());
        assertEquals(2, dao.<String> list("firstName", Filters.eq("lastName", "Grp")).size());

        assertEquals(2L, dao.stream(Filters.eq("lastName", "Grp")).count());
        assertEquals(2L, dao.stream(Filters.eq("lastName", "Grp"), (Jdbc.RowMapper<String>) rs -> rs.getString("first_name")).count());
    }

    // batchGet overloads + id-set operations (count(ids), notExists, batchDeleteByIds).
    @Test
    public void testBatchGetAndIdSetOps() throws SQLException {
        final Long id1 = dao.insert(newUser("BG1", "Set", 30));
        final Long id2 = dao.insert(newUser("BG2", "Set", 31));
        final List<Long> ids = List.of(id1, id2);

        assertEquals(2, dao.batchGet(ids).size());
        assertEquals(2, dao.batchGet(ids, List.of("id", "firstName")).size());
        assertEquals(2, dao.batchGet(ids, 1).size());
        assertEquals(2, dao.count(ids));
        assertFalse(dao.notExists(id1));
        assertTrue(dao.notExists(999999L));
        assertTrue(dao.notExists(Filters.eq("firstName", "nobody")));

        assertEquals(2, dao.batchDeleteByIds(ids));
        assertEquals(0, dao.count(ids));
    }

    // update(Map, Condition) and delete(Condition) drive the by-condition mutation branches.
    @Test
    public void testUpdateAndDeleteByCondition() throws SQLException {
        dao.insert(newUser("UC1", "Mut", 40));
        dao.insert(newUser("UC2", "Mut", 41));

        assertEquals(2, dao.update(Map.of("active", false), Filters.eq("lastName", "Mut")));
        assertEquals(0, dao.list(Filters.eq("active", true).and(Filters.eq("lastName", "Mut"))).size());

        assertEquals(2, dao.delete(Filters.eq("lastName", "Mut")));
        assertEquals(0, dao.count(Filters.eq("lastName", "Mut")));
    }

    // Every property is @ReadOnly (e.g. an entity mapped to a database view), so the entity has no insertable property.
    @Table("user_account")
    public static class UserAccountView {
        @Id
        @ReadOnly
        private Long id;
        @ReadOnly
        private String firstName;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }
    }

    public interface UserAccountViewDao extends com.landawn.abacus.jdbc.dao.ReadOnlyDao<UserAccountView, UserAccountViewDao> {
    }

    public interface UserAccountViewCrudDao extends com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao<UserAccountView, Long, UserAccountViewCrudDao> {
    }

    public interface UncheckedUserAccountViewCrudDao
            extends com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudDao<UserAccountView, Long, UncheckedUserAccountViewCrudDao> {
    }

    // A read-only DAO never inserts: createDao used to fail with "No insertable properties remain after exclusions are applied"
    // while eagerly building the unused INSERT statement for such an entity.
    @Test
    public void testReadOnlyDaoForEntityWithoutInsertableProperty() throws SQLException {
        final Long id = dao.insert(newUser("View", "Only", 30));

        final UserAccountViewDao viewDao = JdbcUtil.createDao(UserAccountViewDao.class, ds);
        assertEquals("View", viewDao.findOnlyOne(Filters.eq("id", id)).get().getFirstName());

        final UserAccountViewCrudDao viewCrudDao = JdbcUtil.createDao(UserAccountViewCrudDao.class, ds);
        assertEquals("View", viewCrudDao.get(id).get().getFirstName());
        assertTrue(viewCrudDao.exists(id));

        final UncheckedUserAccountViewCrudDao uncheckedViewCrudDao = JdbcUtil.createDao(UncheckedUserAccountViewCrudDao.class, ds);
        assertEquals("View", uncheckedViewCrudDao.get(id).get().getFirstName());
        assertEquals(1, uncheckedViewCrudDao.batchGet(List.of(id)).size());
    }

    // Custom @Query SELECT/COUNT/DELETE methods with scalar, entity-list, and int return types.
    public interface CustomQueryDao extends CrudDao<UserAccount, Long, CustomQueryDao> {
        @Query("SELECT first_name FROM user_account WHERE id = ?")
        String firstNameById(long id) throws SQLException;

        @Query("SELECT * FROM user_account WHERE age >= ? ORDER BY age")
        List<UserAccount> findOlderThan(int minAge) throws SQLException;

        @Query("SELECT COUNT(*) FROM user_account WHERE last_name = ?")
        int countByLastName(String lastName) throws SQLException;

        @Query("DELETE FROM user_account WHERE last_name = ?")
        int deleteByLastName(String lastName) throws SQLException;
    }

    @Test
    public void testCustomQueryMethods() throws SQLException {
        final CustomQueryDao cqDao = JdbcUtil.createDao(CustomQueryDao.class, ds);
        final Long id = dao.insert(newUser("Cust", "Query", 40));
        dao.insert(newUser("Cust2", "Query", 50));

        assertEquals("Cust", cqDao.firstNameById(id));
        assertEquals(2, cqDao.findOlderThan(40).size());
        assertEquals(2, cqDao.countByLastName("Query"));
        assertEquals(2, cqDao.deleteByLastName("Query"));
        assertEquals(0, cqDao.countByLastName("Query"));
    }

    public interface ThrowsExceptionQueryDao extends CrudDao<UserAccount, Long, ThrowsExceptionQueryDao> {
        @Query("SELECT COUNT(*) FROM user_account WHERE last_name = ?")
        int countByLastName(String lastName) throws Exception;

        @Query("SELECT no_such_column FROM user_account")
        List<String> selectMissingColumn() throws Exception;

        @Query("SELECT no_such_column FROM user_account")
        List<String> selectMissingColumnThrowsThrowable() throws Throwable;

        // Guard (same behavior before and after the fix): only 'throws UncheckedSQLException' is declared, so a
        // SQLException is still wrapped.
        @Query("SELECT no_such_column FROM user_account")
        List<String> selectMissingColumnUnchecked() throws com.landawn.abacus.exception.UncheckedSQLException;
    }

    // Guard (rejected before and after the fix): declaring both is still contradictory.
    public interface ThrowsBothQueryDao extends CrudDao<UserAccount, Long, ThrowsBothQueryDao> {
        @Query("SELECT COUNT(*) FROM user_account")
        int countAll() throws SQLException, com.landawn.abacus.exception.UncheckedSQLException;
    }

    // 'throws Exception' covers SQLException, but it was also counted as 'throws UncheckedSQLException', so createDao
    // rejected the method as declaring both.
    @Test
    public void testCustomQueryMethodDeclaringThrowsException() throws Throwable {
        final ThrowsExceptionQueryDao teDao = JdbcUtil.createDao(ThrowsExceptionQueryDao.class, ds);
        dao.insert(newUser("Te", "Throws", 40));

        assertEquals(1, teDao.countByLastName("Throws"));
        // The declared 'throws Exception' (or 'throws Throwable') covers the checked SQLException, so it propagates unwrapped.
        assertThrows(SQLException.class, teDao::selectMissingColumn);
        assertThrows(SQLException.class, teDao::selectMissingColumnThrowsThrowable);
        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, teDao::selectMissingColumnUnchecked);

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ThrowsBothQueryDao.class, ds));
    }

    // queryFor* accessors for char/date/time/timestamp/byte[] against the fixed type_probe row,
    // by id and by Condition — the remaining queryFor* builder branches in DaoImpl.
    @Test
    public void testQueryForById_CharDateTimeBytes() throws SQLException {
        assertEquals(OptionalChar.of('A'), typeDao.queryForChar("charVal", 1L));
        assertEquals(java.sql.Date.valueOf("2020-01-15"), typeDao.queryForDate("dateVal", 1L).orElseNull());
        assertEquals(java.sql.Time.valueOf("10:30:00"), typeDao.queryForTime("timeVal", 1L).orElseNull());
        assertEquals(java.sql.Timestamp.valueOf("2020-01-15 10:30:00"), typeDao.queryForTimestamp("tsVal", 1L).orElseNull());
        assertArrayEquals(new byte[] { 1, 2 }, typeDao.queryForBytes("bytesVal", 1L).orElseNull());
    }

    @Test
    public void testQueryForByCondition_CharDateTimeBytes() throws SQLException {
        assertEquals(OptionalChar.of('A'), typeDao.queryForChar("charVal", Filters.eq("id", 1L)));
        assertEquals(java.sql.Date.valueOf("2020-01-15"), typeDao.queryForDate("dateVal", Filters.eq("id", 1L)).orElseNull());
        assertEquals(java.sql.Time.valueOf("10:30:00"), typeDao.queryForTime("timeVal", Filters.eq("id", 1L)).orElseNull());
        assertEquals(java.sql.Timestamp.valueOf("2020-01-15 10:30:00"), typeDao.queryForTimestamp("tsVal", Filters.eq("id", 1L)).orElseNull());
        assertArrayEquals(new byte[] { 1, 2 }, typeDao.queryForBytes("bytesVal", Filters.eq("id", 1L)).orElseNull());
    }

    // Dao default prepareQuery(String)/prepareQuery(Condition)/prepareNamedQuery(String) factory paths.
    @Test
    public void testPrepareQueryAndNamedQuery() throws SQLException {
        final Long id = dao.insert(newUser("Prep", "Q", 33));

        final List<String> names = dao.prepareQuery("SELECT first_name FROM user_account WHERE id = ?").setLong(1, id).list(String.class);
        assertEquals(1, names.size());
        assertEquals("Prep", names.get(0));

        final OptionalInt age = dao.prepareNamedQuery("SELECT age FROM user_account WHERE id = :id").setLong("id", id).queryForInt();
        assertEquals(OptionalInt.of(33), age);

        assertEquals(1, dao.prepareQuery(Filters.eq("id", id)).list(UserAccount.class).size());
    }

    // @Query with a named parameter bound via @Bind drives the named-SQL custom-method dispatch.
    @SqlLogEnabled(true)
    @DaoConfig(addLimitForSingleQuery = true)
    public interface BindDao extends CrudDao<UserAccount, Long, BindDao> {
        @Query("SELECT first_name FROM user_account WHERE age = :age")
        String firstNameByAge(@com.landawn.abacus.jdbc.annotation.Bind("age") int age) throws SQLException;
    }

    @Test
    public void testCreateDao() throws SQLException {
        SqlDialect sqlDialect = SqlDialect.builder().productInfo(ProductInfo.of("SQL Server", "10")).build();
        final BindDao bindDao = JdbcUtil.createDao(BindDao.class, ds, sqlDialect);
        // createDao with an explicit SqlDialect returns a usable proxy...
        assertNotNull(bindDao);
        dao.insert(newUser("Bind", "Me", 77));

        // ...that executes queries against the datasource without error. On SQL Server the
        // addLimitForSingleQuery auto-limit renders as OFFSET/FETCH, whose grammar requires
        // ORDER BY, so it must be skipped for this ORDER-BY-less condition instead of
        // producing an unbuildable query.
        assertDoesNotThrow(() -> {
            bindDao.findFirst(Filters.eq("firstName", "me"));
        });
    }

    // Companion to testCreateDao: when the condition carries its own ORDER BY, the SQL Server
    // auto-limit is still added (ORDER BY ... OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY, which H2
    // also accepts) and findFirst honors the requested order.
    @Test
    public void testCreateDao_SqlServerAutoLimit_WithOrderBy() throws SQLException {
        final SqlDialect sqlDialect = SqlDialect.builder().productInfo(ProductInfo.of("SQL Server", "10")).build();
        final BindDao bindDao = JdbcUtil.createDao(BindDao.class, ds, sqlDialect);
        dao.insert(newUser("Srv", "First", 41));
        dao.insert(newUser("Srv", "Second", 42));

        final Condition orderedCond = Criteria.builder().add(Filters.eq("firstName", "Srv")).orderByDesc("age").build();

        assertEquals("Second", bindDao.findFirst(orderedCond).map(UserAccount::getLastName).orElseNull());
    }

    @Test
    public void testBindNamedQuery() throws SQLException {
        final BindDao bindDao = JdbcUtil.createDao(BindDao.class, ds);
        dao.insert(newUser("Bind", "Me", 77));

        assertEquals("Bind", bindDao.firstNameByAge(77));
    }

    // insert/update/batchInsert/batchUpdate overloads that take an explicit prop-name collection.
    @Test
    public void testInsertUpdateBatch_PropNameVariants() throws SQLException {
        final List<String> writableProps = List.of("firstName", "lastName", "age", "active");

        final Long id = dao.insert(newUser("Ins", "Props", 15), writableProps);
        assertNotNull(id);

        // update(entity, propNamesToUpdate): only "age" is persisted; lastName change is ignored.
        final UserAccount loaded = dao.getOrNull(id);
        loaded.setAge(16);
        loaded.setLastName("Ignored");
        assertEquals(1, dao.update(loaded, List.of("age")));
        final UserAccount after = dao.getOrNull(id);
        assertEquals(16, after.getAge());
        assertEquals("Props", after.getLastName());

        // batchInsert with prop names, with and without an explicit batch size.
        assertEquals(2, dao.batchInsert(List.of(newUser("BI1", "BP", 1), newUser("BI2", "BP", 2)), writableProps).size());
        assertEquals(2, dao.batchInsert(List.of(newUser("BI3", "BP", 3), newUser("BI4", "BP", 4)), writableProps, 1).size());
        assertEquals(4, dao.count(Filters.eq("lastName", "BP")));

        // batchUpdate with prop names, with and without an explicit batch size.
        final List<UserAccount> bp = dao.list(Filters.eq("lastName", "BP"));
        for (final UserAccount x : bp) {
            x.setAge(x.getAge() + 10);
        }
        assertEquals(4, dao.batchUpdate(bp, List.of("age")));
        assertEquals(4, dao.batchUpdate(bp, List.of("age"), 2));
    }

    // forEach (RowConsumer / BiRowConsumer) and foreach (DisposableObjArray) iteration paths.
    @Test
    public void testForEachVariants() throws SQLException {
        dao.insert(newUser("FE1", "Each", 50));
        dao.insert(newUser("FE2", "Each", 51));

        final int[] rowCount = { 0 };
        dao.forEach(Filters.eq("lastName", "Each"), (Jdbc.RowConsumer) rs -> rowCount[0]++);
        assertEquals(2, rowCount[0]);

        final int[] biRowCount = { 0 };
        dao.forEach(Filters.eq("lastName", "Each"), (Jdbc.BiRowConsumer) (rs, cols) -> biRowCount[0]++);
        assertEquals(2, biRowCount[0]);

        final int[] daCount = { 0 };
        dao.foreach(Filters.eq("lastName", "Each"), arr -> daCount[0]++);
        assertEquals(2, daCount[0]);
    }

    // =====================================================================================
    // Annotation-driven custom @Query methods: diverse return types, named params, BindList,
    // SqlFragment template substitution. These drive the large getResultConverter /
    // setParameters dispatch blocks in DaoImpl that the plain-CrudDao tests never reach.
    // =====================================================================================
    public interface AnnotatedQueryDao extends CrudDao<UserAccount, Long, AnnotatedQueryDao> {

        // DEFAULT QueryOperation + Optional return type -> "find first" semantics.
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Optional<UserAccount> findOptByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Optional<UserAccount> selectOnlyOneByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // DEFAULT QueryOperation + List<Entity> with TWO named (@Bind) parameters (multi-bind named-SQL path).
        @Query("SELECT * FROM user_account WHERE age >= :minAge AND last_name = :ln ORDER BY id")
        List<UserAccount> findListByAgeAndLastName(@com.landawn.abacus.jdbc.annotation.Bind("minAge") int minAge,
                @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // DEFAULT QueryOperation + single-column List<String>.
        @Query("SELECT first_name FROM user_account WHERE last_name = :ln ORDER BY id")
        List<String> firstNamesByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // DEFAULT QueryOperation + com.landawn.abacus.util.Dataset return type.
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Dataset datasetByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // DEFAULT QueryOperation + Stream return type -> lazy streaming. A lazily-evaluated Stream return
        // must NOT declare a checked throws clause (DaoImpl rejects it at creation time).
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Stream<UserAccount> streamByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln);

        // @BindList expands the collection into the IN-clause placeholders.
        @Query("SELECT * FROM user_account WHERE id IN ({ids}) ORDER BY id")
        List<UserAccount> byIds(@com.landawn.abacus.jdbc.annotation.BindList("ids") Collection<Long> ids) throws SQLException;

        // @SqlFragment rewrites the {sortCol} token in the SQL text before the statement is prepared.
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY {sortCol}")
        List<UserAccount> findSortedByFragment(@com.landawn.abacus.jdbc.annotation.SqlFragment("sortCol") String sortCol,
                @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // @SqlFragmentList joins the elements verbatim into the {cols} token.
        @Query("SELECT {cols} FROM user_account WHERE last_name = :ln ORDER BY id")
        List<String> firstColumnByFragmentList(@com.landawn.abacus.jdbc.annotation.SqlFragmentList("cols") List<String> cols,
                @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        // Array form: String elements and primitive (non-String) elements are joined verbatim too.
        @Query("SELECT {cols} FROM user_account WHERE last_name = :ln ORDER BY {positions} DESC")
        List<String> firstColumnByFragmentArrays(@com.landawn.abacus.jdbc.annotation.SqlFragmentList("cols") String[] cols,
                @com.landawn.abacus.jdbc.annotation.SqlFragmentList("positions") int[] positions, @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln)
                throws SQLException;
    }

    @Test
    public void testCustomSelect_VariousReturnTypes() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        dao.insert(newUser("Sel1", "Sel", 30));
        dao.insert(newUser("Sel2", "Sel", 40));
        dao.insert(newUser("Sel3", "Sel", 50));

        final Optional<UserAccount> opt = aqDao.findOptByLastName("Sel");
        assertTrue(opt.isPresent());
        assertEquals("Sel1", opt.get().getFirstName());
        assertThrows(com.landawn.abacus.exception.DuplicateResultException.class, () -> aqDao.selectOnlyOneByLastName("Sel"));

        // two @Bind params (age >= 40) -> Sel2, Sel3
        assertEquals(2, aqDao.findListByAgeAndLastName(40, "Sel").size());

        // single-column List<String>
        assertEquals(List.of("Sel1", "Sel2", "Sel3"), aqDao.firstNamesByLastName("Sel"));
    }

    @Test
    public void testCustomSelect_DatasetReturn() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        dao.insert(newUser("Ds1", "Ds", 11));
        dao.insert(newUser("Ds2", "Ds", 12));

        final Dataset dataset = aqDao.datasetByLastName("Ds");
        assertEquals(2, dataset.size());
    }

    // Collection results are created by Suppliers.ofCollection/N.newCollection, which return the plain mutable
    // counterpart for an Immutable* type (ArrayList for ImmutableList, HashSet for ImmutableSet, TreeSet for
    // ImmutableSortedSet); returned as-is, every call of these methods failed with ClassCastException.
    public interface ImmutableCollectionReturnDao extends CrudDao<UserAccount, Long, ImmutableCollectionReturnDao> {
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        ImmutableList<UserAccount> listImmutableByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("SELECT first_name FROM user_account WHERE last_name = :ln ORDER BY id")
        com.landawn.abacus.util.ImmutableSet<String> firstNameSetByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("SELECT first_name FROM user_account WHERE last_name = :ln ORDER BY id")
        com.landawn.abacus.util.ImmutableSortedSet<String> sortedFirstNamesByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln)
                throws SQLException;

        // An ImmutableNavigableSet is also an ImmutableSortedSet: it must not be wrapped as a plain ImmutableSortedSet.
        @Query("SELECT first_name FROM user_account WHERE last_name = :ln ORDER BY id")
        com.landawn.abacus.util.ImmutableNavigableSet<String> navigableFirstNamesByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln)
                throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById
        ImmutableList<UserAccount> listMergedImmutableByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testCustomSelect_ImmutableCollectionReturnTypesAreWrapped() throws SQLException {
        final ImmutableCollectionReturnDao immutableDao = JdbcUtil.createDao(ImmutableCollectionReturnDao.class, ds);
        dao.insert(newUser("Imm2", "Imm", 20));
        dao.insert(newUser("Imm1", "Imm", 10));

        final ImmutableList<UserAccount> list = immutableDao.listImmutableByLastName("Imm");
        assertEquals(List.of("Imm2", "Imm1"), list.stream().map(UserAccount::getFirstName).toList());

        final com.landawn.abacus.util.ImmutableSet<String> nameSet = immutableDao.firstNameSetByLastName("Imm");
        assertEquals(2, nameSet.size());
        assertTrue(nameSet.containsAll(List.of("Imm1", "Imm2")));

        final com.landawn.abacus.util.ImmutableSortedSet<String> sortedNames = immutableDao.sortedFirstNamesByLastName("Imm");
        assertEquals(List.of("Imm1", "Imm2"), new ArrayList<>(sortedNames));

        final com.landawn.abacus.util.ImmutableNavigableSet<String> navigableNames = immutableDao.navigableFirstNamesByLastName("Imm");
        assertEquals(List.of("Imm1", "Imm2"), new ArrayList<>(navigableNames));
        assertEquals("Imm1", navigableNames.lower("Imm2"));

        final ImmutableList<UserAccount> merged = immutableDao.listMergedImmutableByLastName("Imm");
        assertEquals(List.of("Imm2", "Imm1"), merged.stream().map(UserAccount::getFirstName).toList());
    }

    // An Iterable (or SequencedCollection) return type fell through to the single-value dispatch, and the abstract
    // ImmutableCollection failed creating its result collection: every call failed. They are served as a List/ImmutableList.
    public interface IterableReturnDao extends CrudDao<UserAccount, Long, IterableReturnDao> {
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Iterable<UserAccount> iterableByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query(value = "SELECT first_name FROM user_account WHERE last_name = :ln ORDER BY id", op = QueryOperation.list)
        Iterable<String> firstNamesByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        java.util.SequencedCollection<UserAccount> sequencedByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        com.landawn.abacus.util.ImmutableCollection<UserAccount> immutableCollectionByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln)
                throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById
        Iterable<UserAccount> mergedIterableByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testCustomSelect_IterableAndImmutableCollectionReturnTypes() throws SQLException {
        final IterableReturnDao iterableDao = JdbcUtil.createDao(IterableReturnDao.class, ds);
        dao.insert(newUser("It2", "It", 20));
        dao.insert(newUser("It1", "It", 10));

        final List<String> expected = List.of("It2", "It1");

        assertEquals(expected, Stream.of(iterableDao.iterableByLastName("It")).map(UserAccount::getFirstName).toList());
        assertEquals(expected, Stream.of(iterableDao.firstNamesByLastName("It")).toList());
        assertEquals(expected, Stream.of(iterableDao.sequencedByLastName("It")).map(UserAccount::getFirstName).toList());
        assertEquals(expected, Stream.of(iterableDao.mergedIterableByLastName("It")).map(UserAccount::getFirstName).toList());

        final com.landawn.abacus.util.ImmutableCollection<UserAccount> immutable = iterableDao.immutableCollectionByLastName("It");
        assertTrue(immutable instanceof ImmutableList);
        assertEquals(expected, immutable.stream().map(UserAccount::getFirstName).toList());
        assertTrue(Stream.of(iterableDao.iterableByLastName("None")).toList().isEmpty());
    }

    // A raw Collection return type with an explicit list operation failed DAO creation ("must be sub type of Collection"),
    // although QueryOperation.DEFAULT and Iterable are served as a List, and the @MergedById validation accepts it.
    public interface CollectionListOperationDao extends CrudDao<UserAccount, Long, CollectionListOperationDao> {
        @Query(value = "SELECT * FROM user_account WHERE last_name = :ln ORDER BY id", op = QueryOperation.list)
        Collection<UserAccount> collectionByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query(value = "SELECT * FROM user_account WHERE last_name = :ln ORDER BY id", op = QueryOperation.list)
        @com.landawn.abacus.jdbc.annotation.MergedById
        Collection<UserAccount> mergedCollectionByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testCustomSelect_RawCollectionReturnTypeWithListOperation() throws SQLException {
        final CollectionListOperationDao collectionDao = JdbcUtil.createDao(CollectionListOperationDao.class, ds);
        dao.insert(newUser("Co2", "Co", 20));
        dao.insert(newUser("Co1", "Co", 10));

        final List<String> expected = List.of("Co2", "Co1");

        assertEquals(expected, Stream.of(collectionDao.collectionByLastName("Co")).map(UserAccount::getFirstName).toList());
        assertEquals(expected, Stream.of(collectionDao.mergedCollectionByLastName("Co")).map(UserAccount::getFirstName).toList());
    }

    // No collection factory instantiates a SequencedSet: DAO creation accepted such a method, and every call failed with
    // IllegalArgumentException after the query had run. It is served as a LinkedHashSet, keeping the row order.
    public interface SequencedSetReturnDao extends CrudDao<UserAccount, Long, SequencedSetReturnDao> {
        @Query("SELECT last_name FROM user_account WHERE age >= :minAge ORDER BY age")
        java.util.SequencedSet<String> lastNamesFromAge(@com.landawn.abacus.jdbc.annotation.Bind("minAge") int minAge) throws SQLException;

        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById
        java.util.SequencedSet<UserAccount> mergedByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testCustomSelect_SequencedSetReturnType() throws SQLException {
        final SequencedSetReturnDao sequencedSetDao = JdbcUtil.createDao(SequencedSetReturnDao.class, ds);
        dao.insert(newUser("A", "Sq3", 30));
        dao.insert(newUser("B", "Sq1", 10));
        dao.insert(newUser("C", "Sq2", 20));
        dao.insert(newUser("D", "Sq1", 40));

        assertEquals(List.of("Sq1", "Sq2", "Sq3"), new ArrayList<>(sequencedSetDao.lastNamesFromAge(0)));
        assertEquals(List.of("B", "D"), sequencedSetDao.mergedByLastName("Sq1").stream().map(UserAccount::getFirstName).toList());
        assertTrue(sequencedSetDao.lastNamesFromAge(100).isEmpty());
    }

    @Test
    public void testCustomSelect_StreamReturn() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        dao.insert(newUser("St1", "St", 1));
        dao.insert(newUser("St2", "St", 2));
        dao.insert(newUser("St3", "St", 3));

        try (Stream<UserAccount> s = aqDao.streamByLastName("St")) {
            assertEquals(3L, s.count());
        }
    }

    @Test
    public void testCustomSelect_BindList() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        final Long id1 = dao.insert(newUser("B1", "BL", 1));
        final Long id2 = dao.insert(newUser("B2", "BL", 2));
        dao.insert(newUser("B3", "BL", 3));

        final List<UserAccount> result = aqDao.byIds(List.of(id1, id2));
        assertEquals(2, result.size());
        assertEquals(id1, result.get(0).getId());
        assertEquals(id2, result.get(1).getId());
    }

    @Test
    public void testCustomSelect_SqlFragment() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        dao.insert(newUser("F1", "Frag", 30));
        dao.insert(newUser("F2", "Frag", 10));
        dao.insert(newUser("F3", "Frag", 20));

        final List<UserAccount> sorted = aqDao.findSortedByFragment("age", "Frag");
        assertEquals(3, sorted.size());
        assertEquals(10, sorted.get(0).getAge());
        assertEquals(30, sorted.get(2).getAge());
    }

    // @SqlFragmentList elements used to be serialized as JSON, which escaped a quoted identifier "FIRST_NAME" into
    // \"FIRST_NAME\" and produced invalid SQL.
    @Test
    public void testSqlFragmentList_QuotedIdentifierElementIsNotJsonEscaped() throws SQLException {
        final AnnotatedQueryDao aqDao = JdbcUtil.createDao(AnnotatedQueryDao.class, ds);
        dao.insert(newUser("FragList1", "FragList", 20));
        dao.insert(newUser("FragList2", "FragList", 30));

        assertEquals(List.of("FragList1", "FragList2"), aqDao.firstColumnByFragmentList(List.of("\"FIRST_NAME\""), "FragList"));
        assertEquals(List.of("FragList2", "FragList1"), aqDao.firstColumnByFragmentArrays(new String[] { "\"FIRST_NAME\"" }, new int[] { 1 }, "FragList"));
    }

    // SQL referenced by id (@SqlScript/SqlMapper) is stored in its parameterized form ("?" markers). When the
    // method also has a @SqlFragment, the expanded SQL used to be re-parsed from that parameterized text, so the
    // named parameters were lost and binding ':ln' failed at invocation (IllegalArgumentException).
    public interface ScriptFragmentDao extends CrudDao<UserAccount, Long, ScriptFragmentDao> {
        @com.landawn.abacus.jdbc.annotation.SqlScript(id = "sortedByLastName")
        String SORTED_BY_LAST_NAME = "SELECT * FROM user_account WHERE last_name = :ln ORDER BY {sortCol}";

        @Query(id = "sortedByLastName")
        List<UserAccount> findSortedById(@com.landawn.abacus.jdbc.annotation.SqlFragment("sortCol") String sortCol,
                @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query("sortedByLastName")
        List<UserAccount> findSortedByValueId(@com.landawn.abacus.jdbc.annotation.SqlFragment("sortCol") String sortCol,
                @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testCustomSelect_SqlFragmentWithNamedSqlReferencedById() throws SQLException {
        final ScriptFragmentDao scriptDao = JdbcUtil.createDao(ScriptFragmentDao.class, ds);
        dao.insert(newUser("S1", "ScriptFrag", 30));
        dao.insert(newUser("S2", "ScriptFrag", 10));
        dao.insert(newUser("S3", "Other", 20));

        final List<UserAccount> byId = scriptDao.findSortedById("age", "ScriptFrag");
        assertEquals(2, byId.size());
        assertEquals(10, byId.get(0).getAge());
        assertEquals(30, byId.get(1).getAge());

        final List<UserAccount> byValueId = scriptDao.findSortedByValueId("age DESC", "ScriptFrag");
        assertEquals(2, byValueId.size());
        assertEquals(30, byValueId.get(0).getAge());
        assertEquals(10, byValueId.get(1).getAge());
    }

    public interface NamedFragmentDao extends CrudDao<UserAccount, Long, NamedFragmentDao> {
        @Query(value = "SELECT * FROM user_account WHERE {condition} ORDER BY id", fragmentsContainNamedParameters = true)
        List<UserAccount> byAge(@com.landawn.abacus.jdbc.annotation.SqlFragment("condition") String condition,
                @com.landawn.abacus.jdbc.annotation.Bind("minimumAge") int minimumAge) throws SQLException;

        @Query(value = "SELECT * FROM user_account WHERE last_name = :ln AND {condition} ORDER BY id", fragmentsContainNamedParameters = true)
        List<UserAccount> byAgeAndName(@com.landawn.abacus.jdbc.annotation.SqlFragment("condition") String condition,
                @com.landawn.abacus.jdbc.annotation.Bind("minimumAge") int minimumAge, @com.landawn.abacus.jdbc.annotation.Bind("ln") String lastName)
                throws SQLException;

        @Query(value = "SELECT CAST(:now AS TIMESTAMP) AS first_time, {clock}", fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        Dataset clock(@com.landawn.abacus.jdbc.annotation.SqlFragment("clock") String clock) throws SQLException;

        @Query(value = "UPDATE fragment_clock SET now_time = :now, sys_time = {clock} WHERE id = :id", batch = true, fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        int updateClocks(@com.landawn.abacus.jdbc.annotation.SqlFragment("clock") String clock, List<Map<String, Object>> rows) throws SQLException;
    }

    @Test
    public void testNamedParametersIntroducedBySqlFragments() throws SQLException {
        final NamedFragmentDao fragmentDao = JdbcUtil.createDao(NamedFragmentDao.class, ds);
        dao.insert(newUser("Young", "Fragment", 10));
        final long matchingId = dao.insert(newUser("Older", "Fragment", 30));
        dao.insert(newUser("Other", "Name", 40));

        assertEquals(2, fragmentDao.byAge("age >= :minimumAge", 20).size());
        assertEquals(matchingId, fragmentDao.byAgeAndName("age >= :minimumAge", 20, "Fragment").get(0).getId());
        assertTrue(fragmentDao.byAge("age >= :minimumAge", 50).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> fragmentDao.byAge("age >= :differentName", 20));
    }

    @Test
    public void testSystemTimeParametersIntroducedBySqlFragments() throws SQLException {
        final NamedFragmentDao fragmentDao = JdbcUtil.createDao(NamedFragmentDao.class, ds);
        final Dataset result = fragmentDao.clock("CAST(:sysTime AS TIMESTAMP) AS second_time, CAST(:sysDate AS DATE) AS date_value");

        assertEquals(1, result.size());
        assertNotNull(result.get(0, 0));
        assertEquals((Object) result.get(0, 0), (Object) result.get(0, 1));
        assertNotNull(result.get(0, 2));
    }

    @Test
    public void testBatchSystemTimeParametersIntroducedBySqlFragments() throws SQLException {
        final NamedFragmentDao fragmentDao = JdbcUtil.createDao(NamedFragmentDao.class, ds);
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE fragment_clock (id INT PRIMARY KEY, now_time TIMESTAMP, sys_time TIMESTAMP)");
            try {
                statement.executeUpdate("INSERT INTO fragment_clock (id) VALUES (1), (2)");
                assertEquals(2, fragmentDao.updateClocks(":sysTime", List.of(Map.of("id", 1), Map.of("id", 2))));
                try (java.sql.ResultSet rows = statement.executeQuery("SELECT now_time, sys_time FROM fragment_clock ORDER BY id")) {
                    for (int i = 0; i < 2; i++) {
                        assertTrue(rows.next());
                        assertNotNull(rows.getTimestamp(1));
                        assertEquals(rows.getTimestamp(1), rows.getTimestamp(2));
                    }
                    assertFalse(rows.next());
                }
            } finally {
                statement.execute("DROP TABLE fragment_clock");
            }
        }
    }

    // =====================================================================================
    // Explicit @Query op() modes: exists / queryForSingle / findOnlyOne / findFirst / list.
    // Each drives a distinct result-converter branch in DaoImpl.
    // =====================================================================================
    public interface OpQueryDao extends CrudDao<UserAccount, Long, OpQueryDao> {

        @Query(value = "SELECT 1 FROM user_account WHERE last_name = :ln", op = QueryOperation.exists)
        boolean existsByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query(value = "SELECT COUNT(*) FROM user_account WHERE last_name = :ln", op = QueryOperation.queryForSingle)
        long countByLastNameSingle(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query(value = "SELECT first_name FROM user_account WHERE id = :id", op = QueryOperation.queryForSingle)
        String firstNameViaSingle(@com.landawn.abacus.jdbc.annotation.Bind("id") long id) throws SQLException;

        @Query(value = "SELECT * FROM user_account WHERE id = :id", op = QueryOperation.findOnlyOne)
        UserAccount onlyOneById(@com.landawn.abacus.jdbc.annotation.Bind("id") long id) throws SQLException;

        @Query(value = "SELECT * FROM user_account WHERE last_name = :ln ORDER BY age", op = QueryOperation.findFirst)
        Optional<UserAccount> firstByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @Query(value = "SELECT * FROM user_account WHERE last_name = :ln ORDER BY id", op = QueryOperation.list)
        List<UserAccount> listByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testExplicitOp_Variants() throws SQLException {
        final OpQueryDao opDao = JdbcUtil.createDao(OpQueryDao.class, ds);
        final Long id = dao.insert(newUser("Op1", "QueryOperation", 25));
        dao.insert(newUser("Op2", "QueryOperation", 35));

        assertTrue(opDao.existsByLastName("QueryOperation"));
        assertFalse(opDao.existsByLastName("Nope"));
        assertEquals(2L, opDao.countByLastNameSingle("QueryOperation"));
        assertEquals("Op1", opDao.firstNameViaSingle(id));
        assertEquals(25, opDao.onlyOneById(id).getAge());

        final Optional<UserAccount> first = opDao.firstByLastName("QueryOperation");
        assertTrue(first.isPresent());
        assertEquals(25, first.get().getAge());

        assertEquals(2, opDao.listByLastName("QueryOperation").size());
    }

    // =====================================================================================
    // Named INSERT / UPDATE / DELETE custom-SQL methods (:named params): single-bean auto-bind,
    // multi-@Bind, and single-@Bind dispatch into the update-path converters.
    // =====================================================================================
    public interface NamedDmlDao extends CrudDao<UserAccount, Long, NamedDmlDao> {

        // single bean parameter -> named placeholders auto-bound to its properties.
        @Query("INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)")
        void insertNamed(UserAccount entity) throws SQLException;

        // multi @Bind UPDATE returning affected-row count.
        @Query("UPDATE user_account SET age = :age WHERE id = :id")
        int updateAgeNamed(@com.landawn.abacus.jdbc.annotation.Bind("age") int age, @com.landawn.abacus.jdbc.annotation.Bind("id") long id) throws SQLException;

        // single @Bind DELETE returning affected-row count.
        @Query("DELETE FROM user_account WHERE last_name = :ln")
        int deleteNamed(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @Test
    public void testNamedDml() throws SQLException {
        final NamedDmlDao nDao = JdbcUtil.createDao(NamedDmlDao.class, ds);

        nDao.insertNamed(newUser("N1", "Dml", 21));
        assertEquals(1, dao.count(Filters.eq("lastName", "Dml")));

        final Long id = dao.findFirst(Filters.eq("firstName", "N1")).get().getId();
        assertEquals(1, nDao.updateAgeNamed(99, id));
        assertEquals(99, dao.getOrNull(id).getAge());

        assertEquals(1, nDao.deleteNamed("Dml"));
        assertEquals(0, dao.count(Filters.eq("lastName", "Dml")));
    }

    // A bean that is NOT the DAO entity: custom INSERTs into another table must not write the DAO entity's id into it.
    public static class CrossTableEventLog {
        private Long id;
        private String msg;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getMsg() {
            return msg;
        }

        public void setMsg(final String msg) {
            this.msg = msg;
        }
    }

    private static CrossTableEventLog newEventLog(final long id, final String msg) {
        final CrossTableEventLog log = new CrossTableEventLog();
        log.setId(id);
        log.setMsg(msg);
        return log;
    }

    public interface CrossTableInsertDao extends CrudDao<UserAccount, Long, CrossTableInsertDao> {
        @Query("INSERT INTO dao_it_event_log (id, msg) VALUES (:id, :msg)")
        void insertEventLog(CrossTableEventLog log) throws SQLException;

        @Query("INSERT INTO dao_it_event_log (id, msg) VALUES (:id, :msg)")
        long insertEventLogReturningId(CrossTableEventLog log) throws SQLException;

        @Query(value = "INSERT INTO dao_it_event_log (id, msg) VALUES (:id, :msg)", batch = true)
        void batchInsertEventLogs(Collection<CrossTableEventLog> logs) throws SQLException;

        @Query("INSERT INTO dao_it_audit_note (note) VALUES (:note)")
        void insertAuditNote(@com.landawn.abacus.jdbc.annotation.Bind("note") String note) throws SQLException;

        @Query(value = "INSERT INTO dao_it_audit_note (note) VALUES (:note)", batch = true)
        void batchInsertAuditNotes(List<Map<String, Object>> notes) throws SQLException;

        // void INSERTs whose rows may be DAO entities must still request the generated keys to write the ids back.
        @Query("INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)")
        void insertAccount(UserAccount account) throws SQLException;

        @Query(value = "INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)", batch = true)
        void batchInsertAccountsWildcard(Collection<? extends UserAccount> accounts) throws SQLException;

        @SuppressWarnings("rawtypes")
        @Query(value = "INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)", batch = true)
        void batchInsertAccountsRaw(Collection accounts, int batchSize) throws SQLException;

        // One-parameter SQL: NamedQuery binds a null row as a single NULL, so a null row that escapes the entity-batch check is inserted.
        @Query(value = "INSERT INTO user_account (first_name) VALUES (:firstName)", batch = true)
        void batchInsertFirstNames(Collection<? extends UserAccount> accounts) throws SQLException;

        @Query(value = "INSERT INTO user_account (first_name) VALUES (:firstName)", batch = true)
        void batchInsertFirstNamesTyped(List<UserAccount> accounts) throws SQLException;

        @Query(value = "INSERT INTO user_account (first_name, last_name, age, active) VALUES (:firstName, :lastName, :age, :active)", batch = true)
        void batchInsertSerializableAccounts(Collection<? extends java.io.Serializable> accounts) throws SQLException;

        @Query("INSERT INTO dao_it_audit_note (note) VALUES (:note)")
        void insertAuditNoteMap(Map<String, Object> note) throws SQLException;

        // A generic array parameter (GenericArrayType): never the DAO entity.
        @Query("INSERT INTO dao_it_audit_note (note) VALUES (?)")
        <N> void insertAuditNoteArray(N[] note) throws SQLException;

        @Query(value = "INSERT INTO dao_it_audit_note (note) VALUES (:note)", batch = true)
        void batchInsertAuditNoteMaps(Collection<? extends Map<String, Object>> notes) throws SQLException;
    }

    @Table("composite_gen_key")
    public static class CompositeGenKeyRow {
        @Id
        private Long seq;
        @Id
        private String region;
        private String name;

        public Long getSeq() {
            return seq;
        }

        public void setSeq(final Long seq) {
            this.seq = seq;
        }

        public String getRegion() {
            return region;
        }

        public void setRegion(final String region) {
            this.region = region;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface CompositeGenKeyDao extends CrudDao<CompositeGenKeyRow, com.landawn.abacus.util.EntityId, CompositeGenKeyDao> {
        // Simulates a driver that returns only the generated column of a composite key (H2 returns every requested column).
        @Override
        default Jdbc.BiRowMapper<com.landawn.abacus.util.EntityId> idExtractor() {
            return (rs, columnLabels) -> com.landawn.abacus.util.Seid.of("CompositeGenKeyRow").set("seq", rs.getLong(1));
        }

        @Query("INSERT INTO composite_gen_key (region, name) VALUES (:region, :name)")
        com.landawn.abacus.util.EntityId insertRow(CompositeGenKeyRow row) throws SQLException;

        @Query(value = "INSERT INTO composite_gen_key (region, name) VALUES (:region, :name)", batch = true)
        List<com.landawn.abacus.util.EntityId> insertRows(List<CompositeGenKeyRow> rows) throws SQLException;
    }

    private static CompositeGenKeyRow newCompositeGenKeyRow(final String region, final String name) {
        final CompositeGenKeyRow row = new CompositeGenKeyRow();
        row.setRegion(region);
        row.setName(name);
        return row;
    }

    // Regression: when the generated keys cover only part of a composite id, the propNames insert/batchInsert overloads
    // and custom @Query INSERTs returned that partial key ({seq}) instead of the entity's full id ({seq, region}).
    @Test
    public void testInsert_CompositeIdWithPartialGeneratedKeyReturnsFullId() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS composite_gen_key (seq BIGINT GENERATED BY DEFAULT AS IDENTITY, region VARCHAR(8), "
                    + "name VARCHAR(64), PRIMARY KEY (seq, region))");
        }

        try {
            final CompositeGenKeyDao ckDao = JdbcUtil.createDao(CompositeGenKeyDao.class, ds);
            final List<CompositeGenKeyRow> rows = new ArrayList<>();
            final List<com.landawn.abacus.util.EntityId> ids = new ArrayList<>();

            final CompositeGenKeyRow single = newCompositeGenKeyRow("EU", "single");
            rows.add(single);
            ids.add(ckDao.insert(single, List.of("region", "name")));

            final List<CompositeGenKeyRow> batch = List.of(newCompositeGenKeyRow("US", "b1"), newCompositeGenKeyRow("AP", "b2"));
            rows.addAll(batch);
            ids.addAll(ckDao.batchInsert(batch, List.of("region", "name"), 10));

            final CompositeGenKeyRow custom = newCompositeGenKeyRow("SA", "custom");
            rows.add(custom);
            ids.add(ckDao.insertRow(custom));

            final List<CompositeGenKeyRow> customBatch = List.of(newCompositeGenKeyRow("AF", "cb1"), newCompositeGenKeyRow("OC", "cb2"));
            rows.addAll(customBatch);
            ids.addAll(ckDao.insertRows(customBatch));

            assertEquals(rows.size(), ids.size());

            for (int i = 0; i < rows.size(); i++) {
                assertNotNull(rows.get(i).getSeq(), rows.get(i).getName());
                assertEquals(rows.get(i).getSeq(), ids.get(i).get("seq"), rows.get(i).getName());
                assertEquals(rows.get(i).getRegion(), ids.get(i).get("region"), rows.get(i).getName());
            }
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS composite_gen_key");
            }
        }
    }

    // Guard for the keys-requested decision: a void custom INSERT whose (element) type is the DAO entity, a wildcard
    // bounded by it, or unresolvable (raw collection) still requests generated keys and writes the ids back.
    @Test
    public void testCustomVoidInsert_DaoEntityRowsStillReceiveGeneratedIds() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);

        final UserAccount single = newUser("KeysSingle", "KeysRequested", 1);
        crossDao.insertAccount(single);
        assertNotNull(single.getId());
        assertEquals("KeysSingle", dao.getOrNull(single.getId()).getFirstName());

        final List<UserAccount> wildcardRows = List.of(newUser("KeysW1", "KeysRequested", 2), newUser("KeysW2", "KeysRequested", 3));
        crossDao.batchInsertAccountsWildcard(wildcardRows);

        final List<UserAccount> rawRows = List.of(newUser("KeysR1", "KeysRequested", 4), newUser("KeysR2", "KeysRequested", 5));
        crossDao.batchInsertAccountsRaw(rawRows, 1);

        final List<UserAccount> batchRows = new ArrayList<>(wildcardRows);
        batchRows.addAll(rawRows);

        for (final UserAccount row : batchRows) {
            assertNotNull(row.getId(), row.getFirstName());
            assertEquals(row.getFirstName(), dao.getOrNull(row.getId()).getFirstName());
        }
    }

    // Regression: a custom @Query INSERT whose single argument was ANY bean was treated as the DAO entity, so the
    // generated key was written back through the DAO entity's id setter (and read through its id getter) on an
    // unrelated bean, failing after the row had already been inserted.
    @Test
    public void testCustomInsert_OtherBeanArgumentIsNotTreatedAsDaoEntity() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            // BY DEFAULT accepts the bean's explicit ID while providing a genuine generated-key column.
            st.execute("CREATE TABLE IF NOT EXISTS dao_it_event_log (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, msg VARCHAR(64))");
            st.execute("DELETE FROM dao_it_event_log");
        }

        try {
            final CrossTableEventLog first = newEventLog(5, "one");
            crossDao.insertEventLog(first);
            assertEquals(5L, first.getId());

            assertEquals(6L, crossDao.insertEventLogReturningId(newEventLog(6, "two")));

            crossDao.batchInsertEventLogs(List.of(newEventLog(7, "three"), newEventLog(8, "four")));

            assertEquals(4, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_event_log").queryForInt().orElseThrow());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS dao_it_event_log");
            }
        }
    }

    // Regression: a void custom @Query INSERT into a table without the DAO entity's id column always requested that
    // column as a generated key, which drivers that validate the requested names (H2, PostgreSQL) reject.
    @Test
    public void testCustomVoidInsert_IntoTableWithoutDaoIdColumn() throws SQLException {
        final CrossTableInsertDao crossDao = JdbcUtil.createDao(CrossTableInsertDao.class, ds);

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS dao_it_audit_note (note VARCHAR(64))");
            st.execute("DELETE FROM dao_it_audit_note");
        }

        try {
            crossDao.insertAuditNote("single");
            crossDao.batchInsertAuditNotes(List.of(Map.of("note", "batch1"), Map.of("note", "batch2")));

            assertEquals(3, JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM dao_it_audit_note").queryForInt().orElseThrow());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS dao_it_audit_note");
            }
        }
    }

    // =====================================================================================
    // @Handler: a recording handler wired via @Handler(impl=...) must have its beforeInvoke /
    // afterInvoke run around the annotated DAO method (drives the handler wrapper in DaoImpl).
    // =====================================================================================
    public static final class RecordingHandler implements Jdbc.Handler<HandlerDao> {
        static final AtomicInteger BEFORE = new AtomicInteger();
        static final AtomicInteger AFTER = new AtomicInteger();

        @Override
        public void beforeInvoke(final HandlerDao proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if ("handledCount".equals(methodSignature._1.getName())) {
                BEFORE.incrementAndGet();
            }
        }

        @Override
        public void afterInvoke(final Object result, final HandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if ("handledCount".equals(methodSignature._1.getName())) {
                AFTER.incrementAndGet();
            }
        }
    }

    @com.landawn.abacus.jdbc.annotation.Handler(impl = RecordingHandler.class)
    public interface HandlerDao extends CrudDao<UserAccount, Long, HandlerDao> {
        @Query("SELECT COUNT(*) FROM user_account")
        long handledCount() throws SQLException;
    }

    @Test
    public void testHandler_BeforeAfterInvoked() throws SQLException {
        final HandlerDao handlerDao = JdbcUtil.createDao(HandlerDao.class, ds);
        RecordingHandler.BEFORE.set(0);
        RecordingHandler.AFTER.set(0);

        dao.insert(newUser("H1", "Hand", 30));
        assertEquals(1L, handlerDao.handledCount());

        assertEquals(1, RecordingHandler.BEFORE.get());
        assertEquals(1, RecordingHandler.AFTER.get());
    }

    public static final class SharedFailureHandler implements Jdbc.Handler<SharedFailureHandlerDao> {
        static final AssertionError FAILURE = new AssertionError("shared DAO/handler failure");

        @Override
        public void afterInvoke(final Object result, final SharedFailureHandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if ("failWithSharedError".equals(methodSignature._1.getName())) {
                throw FAILURE;
            }
        }
    }

    @com.landawn.abacus.jdbc.annotation.Handler(impl = SharedFailureHandler.class)
    public interface SharedFailureHandlerDao extends CrudDao<UserAccount, Long, SharedFailureHandlerDao> {
        default void failWithSharedError() {
            throw SharedFailureHandler.FAILURE;
        }
    }

    @Test
    public void testHandler_SharedDaoAndAfterFailureDoesNotSelfSuppress() {
        final SharedFailureHandlerDao handlerDao = JdbcUtil.createDao(SharedFailureHandlerDao.class, ds);

        final AssertionError thrown = assertThrows(AssertionError.class, handlerDao::failWithSharedError);

        assertSame(SharedFailureHandler.FAILURE, thrown);
        assertEquals(0, thrown.getSuppressed().length);
    }

    public static final class RethrowPrimaryHandler implements Jdbc.Handler<CyclicFailureHandlerDao> {
        @Override
        public void afterInvoke(final Object result, final CyclicFailureHandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if ("failWithCleanup".equals(methodSignature._1.getName())) {
                throw (AssertionError) args[0];
            }
        }
    }

    public static final class DistinctCleanupHandler implements Jdbc.Handler<CyclicFailureHandlerDao> {
        @Override
        public void afterInvoke(final Object result, final CyclicFailureHandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if ("failWithCleanup".equals(methodSignature._1.getName())) {
                throw (AssertionError) args[1];
            }
        }
    }

    @com.landawn.abacus.jdbc.annotation.Handler(impl = RethrowPrimaryHandler.class)
    @com.landawn.abacus.jdbc.annotation.Handler(impl = DistinctCleanupHandler.class)
    public interface CyclicFailureHandlerDao extends CrudDao<UserAccount, Long, CyclicFailureHandlerDao> {
        default void failWithCleanup(final AssertionError primaryFailure, final AssertionError cleanupFailure) {
            throw primaryFailure;
        }

        default void invokeNestedFailure(final AssertionError primaryFailure, final AssertionError cleanupFailure) {
            failWithCleanup(primaryFailure, cleanupFailure);
        }
    }

    @Test
    public void testHandler_SharedPrimaryFailureDoesNotCreateSuppressionCycle() {
        final CyclicFailureHandlerDao handlerDao = JdbcUtil.createDao(CyclicFailureHandlerDao.class, ds);
        final AssertionError primaryFailure = new AssertionError("DAO failure");
        final AssertionError cleanupFailure = new AssertionError("cleanup failure");

        final AssertionError thrown = assertThrows(AssertionError.class, () -> handlerDao.failWithCleanup(primaryFailure, cleanupFailure));

        assertSame(primaryFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(cleanupFailure, thrown.getSuppressed()[0]);
        assertEquals(0, cleanupFailure.getSuppressed().length);
    }

    @Test
    public void testHandler_NestedSharedPrimaryFailureDoesNotCreateSuppressionCycle() {
        final CyclicFailureHandlerDao handlerDao = JdbcUtil.createDao(CyclicFailureHandlerDao.class, ds);
        final AssertionError primaryFailure = new AssertionError("nested DAO failure");
        final AssertionError cleanupFailure = new AssertionError("nested cleanup failure");

        final AssertionError thrown = assertThrows(AssertionError.class, () -> handlerDao.invokeNestedFailure(primaryFailure, cleanupFailure));

        assertSame(primaryFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(cleanupFailure, thrown.getSuppressed()[0]);
        assertEquals(0, cleanupFailure.getSuppressed().length);
    }

    // =====================================================================================
    // @PerfLog + @SqlLogEnabled: thresholds of 0 force both the SQL-perf and DAO-query-operation-perf log
    // branches to run on a successful call (the happy-path counterpart to the existing
    // begin-transaction-failure restoration test).
    // =====================================================================================
    @com.landawn.abacus.jdbc.annotation.PerfLog(sqlPerfLogThresholdMillis = 0, daoMethodPerfLogThresholdMillis = 0)
    @com.landawn.abacus.jdbc.annotation.SqlLogEnabled
    public interface PerfLogDao extends CrudDao<UserAccount, Long, PerfLogDao> {
        @Query("SELECT COUNT(*) FROM user_account")
        long perfCount() throws SQLException;
    }

    @Test
    public void testPerfLogAndSqlLogEnabled() throws SQLException {
        final PerfLogDao perfDao = JdbcUtil.createDao(PerfLogDao.class, ds);
        dao.insert(newUser("P1", "Perf", 30));
        assertEquals(1L, perfDao.perfCount());
    }

    // =====================================================================================
    // @Transactional default methods (commit + rollback-on-exception) and a plain default
    // method composing other DAO methods (DaoImpl special-cases interface default methods).
    // =====================================================================================
    public interface TxDao extends CrudDao<UserAccount, Long, TxDao> {

        @com.landawn.abacus.jdbc.annotation.Transactional
        default void insertTwoInTx(final UserAccount a, final UserAccount b) throws SQLException {
            insert(a);
            insert(b);
        }

        @com.landawn.abacus.jdbc.annotation.Transactional
        default void insertThenFail(final UserAccount a) throws SQLException {
            insert(a);
            throw new RuntimeException("intentional rollback");
        }

        // plain (non-transactional) default method that delegates to inherited DAO methods.
        default Optional<UserAccount> findByFullName(final String first, final String last) throws SQLException {
            return findFirst(Filters.eq("firstName", first).and(Filters.eq("lastName", last)));
        }
    }

    @Test
    public void testTransactional_Commit() throws SQLException {
        final TxDao txDao = JdbcUtil.createDao(TxDao.class, ds);
        txDao.insertTwoInTx(newUser("Tx1", "Commit", 1), newUser("Tx2", "Commit", 2));
        assertEquals(2, dao.count(Filters.eq("lastName", "Commit")));
    }

    @Test
    public void testTransactional_Rollback() throws SQLException {
        final TxDao txDao = JdbcUtil.createDao(TxDao.class, ds);
        assertThrows(RuntimeException.class, () -> txDao.insertThenFail(newUser("Tx3", "Rolled", 3)));
        // the insert inside the failed transaction must have been rolled back.
        assertEquals(0, dao.count(Filters.eq("lastName", "Rolled")));
    }

    @Test
    public void testDefaultMethod_Dispatch() throws SQLException {
        final TxDao txDao = JdbcUtil.createDao(TxDao.class, ds);
        dao.insert(newUser("Def", "Method", 44));

        final Optional<UserAccount> found = txDao.findByFullName("Def", "Method");
        assertTrue(found.isPresent());
        assertEquals(44, found.get().getAge());
    }

    // =====================================================================================
    // @Cache + @CacheResult on a NonUpdate DAO: the second call with identical args is served
    // from cache, so data inserted after the first call is NOT reflected (proves cache hit).
    // =====================================================================================
    @com.landawn.abacus.jdbc.annotation.Cache(capacity = 100, evictDelayMillis = 60000)
    public interface CachedUserDao extends NonUpdateCrudDao<UserAccount, Long, CachedUserDao> {
        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true)
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        List<UserAccount> findCachedByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    @com.landawn.abacus.jdbc.annotation.Cache(capacity = 100, evictDelayMillis = 60000)
    public interface CachedInsertProbeDao extends NonUpdateCrudDao<UserAccount, Long, CachedInsertProbeDao> {
        // Explicit @CacheResult(enabled = true) on a write method is rejected at DAO creation.
        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true)
        @Query("INSERT INTO cache_insert_probe (note) VALUES (:note)")
        int addProbe(@com.landawn.abacus.jdbc.annotation.Bind("note") String note) throws SQLException;
    }

    @com.landawn.abacus.jdbc.annotation.Cache(capacity = 100, evictDelayMillis = 60000)
    @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, filter = { "execute", "updated" })
    public interface NamedCachedReadDao extends NonUpdateCrudDao<UserAccount, Long, NamedCachedReadDao> {
        @Query("SELECT COUNT(*) FROM user_account")
        long executeReport() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM user_account")
        long updatedCount() throws SQLException;

        @Query("INSERT INTO cache_insert_probe(note) VALUES (:note)")
        long executeProbe(@com.landawn.abacus.jdbc.annotation.Bind("note") String note) throws SQLException;
    }

    @Test
    public void testCacheResult_UsesTheCustomQueryOperationInsteadOfItsName() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE cache_insert_probe(id BIGINT GENERATED ALWAYS AS IDENTITY, note VARCHAR(64))");
            try {
                final NamedCachedReadDao readDao = JdbcUtil.createDao(NamedCachedReadDao.class, ds);
                assertEquals(0L, readDao.executeReport());
                assertEquals(0L, readDao.updatedCount());
                st.execute("INSERT INTO user_account(first_name) VALUES('after cache')");

                // Both type-level and method-level annotations cache SELECTs whose names look like writes.
                assertEquals(0L, readDao.executeReport());
                assertEquals(0L, readDao.updatedCount());
                // The same type-level filter must never cache an actual write.
                assertEquals(1L, readDao.executeProbe("same"));
                assertEquals(2L, readDao.executeProbe("same"));
            } finally {
                st.execute("DROP TABLE cache_insert_probe");
            }
        }
    }

    @Test
    public void testCacheResult_onCustomInsertIsNotServedFromTheCache() throws SQLException {
        // Explicit method-level @CacheResult(enabled = true) on a custom INSERT write fails fast at DAO creation.
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(CachedInsertProbeDao.class, ds));
        assertTrue(ex.getMessage().contains("@CacheResult(enabled = true) is not supported on write method"), ex.getMessage());
    }

    @Test
    public void testCachedQuery_Cached() throws SQLException {
        final CachedUserDao cachedDao = JdbcUtil.createDao(CachedUserDao.class, ds);

        dao.insert(newUser("C1", "CacheGrp", 10));
        // first call populates the cache for arg "CacheGrp".
        assertEquals(1, cachedDao.findCachedByLastName("CacheGrp").size());

        // mutate the underlying table via a different DAO -> the cache is NOT invalidated.
        dao.insert(newUser("C2", "CacheGrp", 11));
        dao.insert(newUser("C3", "CacheGrp", 12));

        // second call with the same arg returns the cached (now stale) result of size 1.
        assertEquals(1, cachedDao.findCachedByLastName("CacheGrp").size());

        // a different arg is a cache miss -> fresh query against the (empty for this name) table.
        assertEquals(0, cachedDao.findCachedByLastName("CacheOther").size());
    }

    @com.landawn.abacus.jdbc.annotation.Cache(capacity = 100, evictDelayMillis = 60000)
    public interface JsonCachedUserDao extends NonUpdateCrudDao<UserAccount, Long, JsonCachedUserDao> {
        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON)
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        List<UserAccount> findJsonCachedByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON)
        @Query("SELECT id, first_name, last_name, age, active FROM user_account WHERE last_name = :ln ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MappedByKey(value = "id", mapClass = java.util.LinkedHashMap.class)
        Map<Long, UserAccount> findJsonCachedMapByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON)
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Optional<UserAccount> findJsonCachedFirstByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    // Regression: JSON cache serialization deserialized the copy through the runtime class alone
    // (e.g. ArrayList.class), erasing the declared generic type arguments, so a cache hit returned a
    // List/Map/Optional of HashMaps instead of entities (ClassCastException in the caller).
    @Test
    public void testCachedQuery_JsonSerialization_KeepsElementType() throws SQLException {
        final JsonCachedUserDao cachedDao = JdbcUtil.createDao(JsonCachedUserDao.class, ds);
        final long id = dao.insert(newUser("J1", "JsonGrp", 10));

        final List<UserAccount> first = cachedDao.findJsonCachedByLastName("JsonGrp");
        final List<UserAccount> second = cachedDao.findJsonCachedByLastName("JsonGrp");

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        assertEquals(UserAccount.class, ((List<?>) first).get(0).getClass());
        assertEquals(UserAccount.class, ((List<?>) second).get(0).getClass());
        assertEquals("J1", second.get(0).getFirstName());

        cachedDao.findJsonCachedMapByLastName("JsonGrp");
        final Map<Long, UserAccount> cachedMap = cachedDao.findJsonCachedMapByLastName("JsonGrp");
        assertEquals(java.util.LinkedHashMap.class, cachedMap.getClass());
        assertEquals(Long.class, ((Map<?, ?>) cachedMap).keySet().iterator().next().getClass());
        assertEquals(UserAccount.class, ((Map<?, ?>) cachedMap).values().iterator().next().getClass());
        assertEquals("J1", cachedMap.get(id).getFirstName());

        cachedDao.findJsonCachedFirstByLastName("JsonGrp");
        final Optional<UserAccount> cachedFirst = cachedDao.findJsonCachedFirstByLastName("JsonGrp");
        assertEquals(UserAccount.class, ((Optional<?>) cachedFirst).get().getClass());
        assertEquals("J1", cachedFirst.get().getFirstName());
    }

    public interface ImmutableCachedUserDao extends NonUpdateCrudDao<UserAccount, Long, ImmutableCachedUserDao> {
        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON)
        default ImmutableList<UserAccount> listJsonImmutable(final String lastName) throws SQLException {
            return ImmutableList.wrap(list(Filters.eq("lastName", lastName)));
        }

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.KRYO)
        default ImmutableList<UserAccount> listKryoImmutable(final String lastName) throws SQLException {
            return ImmutableList.wrap(list(Filters.eq("lastName", lastName)));
        }

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON)
        default com.landawn.abacus.util.ImmutableMap<Long, UserAccount> getJsonImmutableMap(final Long id) throws SQLException {
            return com.landawn.abacus.util.ImmutableMap.wrap(Map.of(id, getOrNull(id)));
        }

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.KRYO)
        default com.landawn.abacus.util.ImmutableMap<Long, UserAccount> getKryoImmutableMap(final Long id) throws SQLException {
            return com.landawn.abacus.util.ImmutableMap.wrap(Map.of(id, getOrNull(id)));
        }

        @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.KRYO)
        default com.landawn.abacus.util.ImmutableNavigableMap<Long, UserAccount> getKryoImmutableSortedMap(final String lastName) throws SQLException {
            final java.util.TreeMap<Long, UserAccount> users = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
            for (final UserAccount user : list(Filters.eq("lastName", lastName))) {
                users.put(user.getId(), user);
            }
            return com.landawn.abacus.util.ImmutableNavigableMap.wrap(users);
        }
    }

    @Test
    public void testJsonCachedImmutableCollectionsCopyMutableEntities() throws SQLException {
        final ImmutableCachedUserDao cachedDao = JdbcUtil.createDao(ImmutableCachedUserDao.class, ds);
        dao.insert(newUser("original", "ImmutableJsonList", 1));
        assertCachedEntityCopies(() -> cachedDao.listJsonImmutable("ImmutableJsonList").get(0));
    }

    @Test
    public void testKryoCachedImmutableCollectionsCopyMutableEntities() throws SQLException {
        final ImmutableCachedUserDao cachedDao = JdbcUtil.createDao(ImmutableCachedUserDao.class, ds);
        dao.insert(newUser("original", "ImmutableKryoList", 1));
        assertCachedEntityCopies(() -> cachedDao.listKryoImmutable("ImmutableKryoList").get(0));
    }

    @Test
    public void testJsonCachedImmutableMapsCopyMutableEntities() throws SQLException {
        final ImmutableCachedUserDao cachedDao = JdbcUtil.createDao(ImmutableCachedUserDao.class, ds);
        final long id = dao.insert(newUser("original", "ImmutableJsonMap", 1));
        assertCachedEntityCopies(() -> cachedDao.getJsonImmutableMap(id).get(id));
    }

    @Test
    public void testKryoCachedImmutableMapsCopyMutableEntities() throws SQLException {
        final ImmutableCachedUserDao cachedDao = JdbcUtil.createDao(ImmutableCachedUserDao.class, ds);
        final long id = dao.insert(newUser("original", "ImmutableKryoMap", 1));
        assertCachedEntityCopies(() -> cachedDao.getKryoImmutableMap(id).get(id));
    }

    @Test
    public void testKryoCachedImmutableSortedMapsKeepComparatorAndCopyEntities() throws SQLException {
        final ImmutableCachedUserDao cachedDao = JdbcUtil.createDao(ImmutableCachedUserDao.class, ds);
        final long firstId = dao.insert(newUser("original", "ImmutableKryoSortedMap", 1));
        final long secondId = dao.insert(newUser("original", "ImmutableKryoSortedMap", 1));
        assertCachedEntityCopies(() -> cachedDao.getKryoImmutableSortedMap("ImmutableKryoSortedMap").get(firstId));
        assertEquals(Math.max(firstId, secondId), cachedDao.getKryoImmutableSortedMap("ImmutableKryoSortedMap").firstKey());
    }

    private static void assertCachedEntityCopies(final Throwables.Supplier<UserAccount, SQLException> lookup) throws SQLException {
        final UserAccount original = lookup.get();
        original.setFirstName("changed after cache write");
        final UserAccount cached = lookup.get();
        assertEquals("original", cached.getFirstName());
        cached.setFirstName("changed after cache read");
        assertEquals("original", lookup.get().getFirstName());
    }

    @com.landawn.abacus.jdbc.annotation.Cache(capacity = 100, evictDelayMillis = 60000)
    @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON, filter = {
            "findFirst", "get", "query" })
    public interface JsonCachedBuiltInUserDao extends NonUpdateCrudDao<UserAccount, Long, JsonCachedBuiltInUserDao> {
        // Only a default method can return a java.util.Optional (abstract DAO methods reject it); "get" puts it under the cache.
        default java.util.Optional<UserAccount> getAsJdkOptional(final long id) throws SQLException {
            return get(id).toJdkOptional();
        }
    }

    // Regression: built-in methods declare value holders over type variables (Optional<T> get(ID), Optional<T>
    // findFirst(Condition), <V> Nullable<V> queryForSingleValue(...)). The JSON cache copy deserialized them through
    // that unresolved declared type, so a cache hit held the entity's JSON String instead of the loaded entity.
    @Test
    public void testCachedQuery_JsonSerialization_BuiltInValueHoldersKeepValueType() throws SQLException {
        final JsonCachedBuiltInUserDao cachedDao = JdbcUtil.createDao(JsonCachedBuiltInUserDao.class, ds);
        final long id = dao.insert(newUser("JB1", "JsonBuiltIn", 10));

        cachedDao.get(id);
        final Optional<UserAccount> cachedById = cachedDao.get(id);
        assertEquals(UserAccount.class, ((Optional<?>) cachedById).get().getClass());
        assertEquals("JB1", cachedById.get().getFirstName());

        cachedDao.findFirst(Filters.eq("lastName", "JsonBuiltIn"));
        final Optional<UserAccount> cachedFirst = cachedDao.findFirst(Filters.eq("lastName", "JsonBuiltIn"));
        assertEquals(UserAccount.class, ((Optional<?>) cachedFirst).get().getClass());
        assertEquals(id, cachedFirst.get().getId());

        cachedDao.queryForSingleValue("id", Filters.eq("lastName", "JsonBuiltIn"), Long.class);
        final Nullable<Long> cachedValue = cachedDao.queryForSingleValue("id", Filters.eq("lastName", "JsonBuiltIn"), Long.class);
        assertEquals(Long.class, ((Nullable<?>) cachedValue).get().getClass());
        assertEquals(id, cachedValue.get().longValue());

        cachedDao.queryForSingleValue("firstName", Filters.eq("lastName", "JsonBuiltIn"), String.class);
        assertEquals("JB1", cachedDao.queryForSingleValue("firstName", Filters.eq("lastName", "JsonBuiltIn"), String.class).get());
    }

    // A row whose value is SQL NULL is a present null, distinct from no row at all; the cached copy must keep that.
    @Test
    public void testCachedQuery_JsonSerialization_NullableKeepsPresentNull() throws SQLException {
        final JsonCachedBuiltInUserDao cachedDao = JdbcUtil.createDao(JsonCachedBuiltInUserDao.class, ds);
        dao.insert(newUser(null, "JsonBuiltInNull", 11));

        cachedDao.queryForSingleValue("firstName", Filters.eq("lastName", "JsonBuiltInNull"), String.class);
        final Nullable<String> cachedNullValue = cachedDao.queryForSingleValue("firstName", Filters.eq("lastName", "JsonBuiltInNull"), String.class);
        assertTrue(cachedNullValue.isPresent());
        assertTrue(cachedNullValue.isNull());
    }

    // Regression: a Dataset was JSON-copied without its column types, so a cache hit read its values back untyped
    // (the BIGINT id column came back holding an Integer).
    @Test
    public void testCachedQuery_JsonSerialization_DatasetKeepsColumnValueTypes() throws SQLException {
        final JsonCachedBuiltInUserDao cachedDao = JdbcUtil.createDao(JsonCachedBuiltInUserDao.class, ds);
        dao.insert(newUser("JD1", "JsonDataset", 10));

        final Dataset first = cachedDao.query(Filters.eq("lastName", "JsonDataset"));
        final Dataset cached = cachedDao.query(Filters.eq("lastName", "JsonDataset"));

        assertEquals(first.columnNames(), cached.columnNames());
        assertEquals(1, cached.size());

        for (final String columnName : first.columnNames()) {
            final Object expected = first.getColumn(columnName).get(0);
            final Object actual = cached.getColumn(columnName).get(0);

            assertEquals(expected == null ? null : expected.getClass(), actual == null ? null : actual.getClass(), columnName);
            assertEquals(expected, actual, columnName);
        }
    }

    // The thread-local cache of openDaoCacheScope() copies with the method's serialization too (JSON here), so a hit
    // inside the scope must also hold the loaded entity rather than its JSON String.
    @Test
    public void testCachedQuery_JsonSerialization_LocalThreadCacheKeepsValueType() throws SQLException {
        final JsonCachedBuiltInUserDao cachedDao = JdbcUtil.createDao(JsonCachedBuiltInUserDao.class, ds);
        final long id = dao.insert(newUser("JL1", "JsonLocal", 13));

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            cachedDao.get(id);
            final Optional<UserAccount> cached = cachedDao.get(id);
            assertEquals(UserAccount.class, ((Optional<?>) cached).get().getClass());
            assertEquals("JL1", cached.get().getFirstName());
        }
    }

    // Guard (passes before and after the value-holder fix): primitive optionals, empty holders and a declared
    // java.util.Optional keep their values on a hit. Data changed through another DAO after the first calls proves the
    // second calls are served from the cache.
    @Test
    public void testCachedQuery_JsonSerialization_PrimitiveEmptyAndJdkHoldersRoundTrip() throws SQLException {
        final JsonCachedBuiltInUserDao cachedDao = JdbcUtil.createDao(JsonCachedBuiltInUserDao.class, ds);
        final long id = dao.insert(newUser("JP1", "JsonPrimitive", 12));

        assertEquals(12, cachedDao.queryForInt("age", Filters.eq("lastName", "JsonPrimitive")).get());
        assertEquals(id, cachedDao.queryForLong("id", Filters.eq("lastName", "JsonPrimitive")).get());
        assertEquals("JP1", cachedDao.getAsJdkOptional(id).get().getFirstName());
        assertFalse(cachedDao.queryForString("firstName", Filters.eq("lastName", "JsonNoRowYet")).isPresent());

        assertEquals(1, dao.update(Map.of("age", 99, "firstName", "JP2"), id));
        dao.insert(newUser("JN1", "JsonNoRowYet", 1));

        assertEquals(12, cachedDao.queryForInt("age", Filters.eq("lastName", "JsonPrimitive")).get());
        assertEquals(id, cachedDao.queryForLong("id", Filters.eq("lastName", "JsonPrimitive")).get());
        final java.util.Optional<UserAccount> cachedJdk = cachedDao.getAsJdkOptional(id);
        assertEquals(UserAccount.class, ((java.util.Optional<?>) cachedJdk).get().getClass());
        assertEquals("JP1", cachedJdk.get().getFirstName());
        assertFalse(cachedDao.queryForString("firstName", Filters.eq("lastName", "JsonNoRowYet")).isPresent());
    }

    // =====================================================================================
    // @MappedByKey (Map-returning query keyed by a column) and @MergedById (row merge by id).
    // =====================================================================================
    public interface MappedUserDao extends CrudDao<UserAccount, Long, MappedUserDao> {
        @Query("SELECT id, first_name, last_name, age, active FROM user_account ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MappedByKey("id")
        Map<Long, UserAccount> findAllMapped() throws SQLException;

        @Query("SELECT id, first_name, last_name, age, active FROM user_account WHERE id = :id")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<UserAccount> findMergedById(@com.landawn.abacus.jdbc.annotation.Bind("id") long id) throws SQLException;

        @Query("SELECT id, first_name, last_name, age, active FROM user_account ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        List<UserAccount> listMerged() throws SQLException;

        @Query("SELECT id, first_name, last_name, age, active FROM user_account UNION ALL SELECT id, first_name, last_name, age, active FROM user_account")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<UserAccount> queryForUniqueMerged() throws SQLException;

        @Query(value = "SELECT id, first_name, last_name, age, active FROM user_account UNION ALL SELECT id, first_name, last_name, age, active FROM user_account", op = QueryOperation.findOnlyOne)
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<UserAccount> uniqueMerged() throws SQLException;

        @Query(value = "SELECT id, first_name, last_name, age, active FROM user_account ORDER BY id", op = QueryOperation.findFirst)
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<UserAccount> queryForUniqueMergedFirst() throws SQLException;
    }

    @Table("mapped_base_row")
    public static abstract class MappedBase {
        @Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    public static class MappedBaseRow extends MappedBase {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface MappedBaseValueDao extends CrudDao<MappedBaseRow, Long, MappedBaseValueDao> {
        @Query("SELECT id, name FROM mapped_base_row ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MappedByKey("id")
        Map<Long, MappedBase> findAllMapped() throws SQLException;

        @Query("SELECT id, name FROM mapped_base_row UNION ALL SELECT id, name FROM mapped_base_row ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        List<MappedBase> listMerged() throws SQLException;

        @Query("SELECT id, name FROM mapped_base_row WHERE id = :id UNION ALL SELECT id, name FROM mapped_base_row WHERE id = :id")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<MappedBase> findOnlyOneMerged(@com.landawn.abacus.jdbc.annotation.Bind("id") long id) throws SQLException;

        @Query("SELECT id, name FROM mapped_base_row UNION ALL SELECT id, name FROM mapped_base_row")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<MappedBase> findOnlyOneMerged() throws SQLException;
    }

    @Test
    public void testMergedById_AbstractSupertypeListAndOptional() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE mapped_base_row(id BIGINT PRIMARY KEY, name VARCHAR(64))");
            try {
                final MappedBaseValueDao baseDao = JdbcUtil.createDao(MappedBaseValueDao.class, ds);
                assertTrue(baseDao.listMerged().isEmpty());
                assertFalse(baseDao.findOnlyOneMerged(1L).isPresent());
                st.execute("INSERT INTO mapped_base_row VALUES(1,'a'),(2,'b')");

                // Each ID occurs twice in the query, but both return shapes must contain concrete DAO entities.
                final List<MappedBase> rows = baseDao.listMerged();
                assertEquals(2, rows.size());
                assertTrue(rows.get(0) instanceof MappedBaseRow);
                assertEquals("a", ((MappedBaseRow) rows.get(0)).getName());
                assertEquals("b", ((MappedBaseRow) rows.get(1)).getName());
                final MappedBase found = baseDao.findOnlyOneMerged(1L).get();
                assertTrue(found instanceof MappedBaseRow);
                assertEquals("a", ((MappedBaseRow) found).getName());
                assertThrows(DuplicateResultException.class, baseDao::findOnlyOneMerged);
            } finally {
                st.execute("DROP TABLE mapped_base_row");
            }
        }
    }

    // @MappedByKey documents that the map's value type may be a supertype of the entity. The rows were mapped into that
    // declared supertype instead of the entity, so an abstract supertype failed the conversion on every call.
    @Test
    public void testMappedByKey_SupertypeValueTypeReturnsTheEntity() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE mapped_base_row (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("INSERT INTO mapped_base_row VALUES (1, 'a'), (2, 'b')");
        }

        try {
            final MappedBaseValueDao baseDao = JdbcUtil.createDao(MappedBaseValueDao.class, ds);
            final Map<Long, MappedBase> map = baseDao.findAllMapped();

            assertEquals(2, map.size());
            assertTrue(map.get(1L) instanceof MappedBaseRow);
            assertEquals("a", ((MappedBaseRow) map.get(1L)).getName());
            assertEquals("b", ((MappedBaseRow) map.get(2L)).getName());
        } finally {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE mapped_base_row");
            }
        }
    }

    @com.landawn.abacus.jdbc.annotation.CacheResult(enabled = true, serialization = com.landawn.abacus.jdbc.annotation.CacheSerialization.JSON, filter = "cached")
    public interface CachedMappedBaseDao extends NonUpdateCrudDao<MappedBaseRow, Long, CachedMappedBaseDao> {
        @Query("SELECT id, first_name AS name FROM user_account WHERE id = ?")
        @com.landawn.abacus.jdbc.annotation.MappedByKey
        Map<Number, MappedBase> cachedMap(long id) throws SQLException;

        @Query("SELECT id, first_name AS name FROM user_account WHERE id = ?")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        List<MappedBase> cachedList(long id) throws SQLException;

        @Query("SELECT id, first_name AS name FROM user_account WHERE id = ?")
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        Optional<MappedBase> cachedOptional(long id) throws SQLException;
    }

    @Test
    public void testJsonCachedMappedByKeyRetainsConcreteKeyAndValue() throws SQLException {
        final CachedMappedBaseDao cached = JdbcUtil.createDao(CachedMappedBaseDao.class, ds);
        final long id = dao.insert(newUser("map", "Mapped", 22));
        ((MappedBaseRow) cached.cachedMap(id).get(id)).setName("changed");
        dao.deleteById(id);

        final Map<Number, MappedBase> copy = cached.cachedMap(id);
        assertEquals(Long.class, copy.keySet().iterator().next().getClass());
        assertEquals("map", ((MappedBaseRow) copy.get(id)).getName());
    }

    @Test
    public void testJsonCachedMergedListRetainsConcreteEntity() throws SQLException {
        final CachedMappedBaseDao cached = JdbcUtil.createDao(CachedMappedBaseDao.class, ds);
        final long id = dao.insert(newUser("list", "Mapped", 22));
        ((MappedBaseRow) cached.cachedList(id).getFirst()).setName("changed");
        dao.deleteById(id);

        assertEquals("list", ((MappedBaseRow) cached.cachedList(id).getFirst()).getName());
    }

    @Test
    public void testJsonCachedMergedOptionalRetainsConcreteEntity() throws SQLException {
        final CachedMappedBaseDao cached = JdbcUtil.createDao(CachedMappedBaseDao.class, ds);
        final long id = dao.insert(newUser("optional", "Mapped", 22));
        ((MappedBaseRow) cached.cachedOptional(id).get()).setName("changed");
        dao.deleteById(id);

        assertEquals("optional", ((MappedBaseRow) cached.cachedOptional(id).get()).getName());
    }

    // @MappedByKey returns a Map keyed by the named column value.
    @Test
    public void testMappedByKey() throws SQLException {
        final long id1 = dao.insert(newUser("Map1", "Grp", 10));
        final long id2 = dao.insert(newUser("Map2", "Grp", 20));
        final MappedUserDao mDao = JdbcUtil.createDao(MappedUserDao.class, ds);

        final Map<Long, UserAccount> map = mDao.findAllMapped();
        assertEquals(2, map.size());
        assertEquals("Map1", map.get(id1).getFirstName());
        assertEquals("Map2", map.get(id2).getFirstName());
    }

    // @MergedById collapses rows sharing an id into a single entity (Optional return).
    @Test
    public void testMergedById_Optional() throws SQLException {
        final long id = dao.insert(newUser("Merge", "One", 33));
        final MappedUserDao mDao = JdbcUtil.createDao(MappedUserDao.class, ds);

        final Optional<UserAccount> found = mDao.findMergedById(id);
        assertTrue(found.isPresent());
        assertEquals(33, found.get().getAge());
    }

    // @MergedById over a multi-row list result (one entity per distinct id).
    @Test
    public void testMergedById_List() throws SQLException {
        dao.insert(newUser("ML1", "G", 1));
        dao.insert(newUser("ML2", "G", 2));
        final MappedUserDao mDao = JdbcUtil.createDao(MappedUserDao.class, ds);

        final List<UserAccount> list = mDao.listMerged();
        assertEquals(2, list.size());
    }

    @Test
    public void testMergedByIdUniqueQueriesCheckMergedEntityCount() throws SQLException {
        final MappedUserDao mergedDao = JdbcUtil.createDao(MappedUserDao.class, ds);
        assertTrue(mergedDao.queryForUniqueMerged().isEmpty());
        assertTrue(mergedDao.uniqueMerged().isEmpty());

        final long firstId = dao.insert(newUser("Unique", "Merged", 10));
        // UNION ALL returns two rows for one ID; uniqueness applies after merging those rows.
        assertEquals(firstId, mergedDao.queryForUniqueMerged().get().getId());
        assertEquals(firstId, mergedDao.uniqueMerged().get().getId());

        dao.insert(newUser("Another", "Merged", 20));
        assertThrows(DuplicateResultException.class, mergedDao::queryForUniqueMerged);
        assertThrows(DuplicateResultException.class, mergedDao::uniqueMerged);
        // An explicit operation takes precedence over a uniqueness-style method name.
        assertEquals(firstId, mergedDao.queryForUniqueMergedFirst().get().getId());
    }

    public interface InvalidPrefixObjectListDao extends CrudDao<UserAccount, Long, InvalidPrefixObjectListDao> {
        // Object is not a concrete bean class: rejected eagerly at DAO creation instead of failing on every call.
        @Query("SELECT id, first_name FROM user_account ORDER BY id")
        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("u=user")
        List<Object> listWithPrefixMapping() throws SQLException;
    }

    public interface PrefixMappedObjectListDao extends CrudDao<UserAccount, Long, PrefixMappedObjectListDao> {
        // An abstract collection type has no result collection supplier: the lazy row stream is already created when
        // the supplier lookup fails with IllegalArgumentException, and that stream is never consumed or closed.
        @Query("SELECT id, first_name FROM user_account ORDER BY id")
        AbstractUserBag<UserAccount> listIntoAbstractCollection() throws SQLException;
    }

    public abstract static class AbstractUserBag<E> extends java.util.AbstractCollection<E> {
    }

    // Regression: a custom @Query method whose result mapping failed before the query executed threw without closing
    // the prepared query, so every call leaked its statement and its pooled connection.
    @Test
    public void testCustomQuery_ResultMappingSetupFailureReleasesConnection() throws SQLException {
        final DataSource scratchDs = JdbcUtil.createHikariDataSource("jdbc:h2:mem:daoimpl_query_leak;DB_CLOSE_DELAY=-1", "sa", "");

        try {
            try (Connection conn = scratchDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS user_account (id BIGINT AUTO_INCREMENT PRIMARY KEY, first_name VARCHAR(64), "
                        + "last_name VARCHAR(64), age INT, active BOOLEAN)");
            }

            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidPrefixObjectListDao.class, scratchDs));

            final PrefixMappedObjectListDao prefixDao = JdbcUtil.createDao(PrefixMappedObjectListDao.class, scratchDs);
            final com.zaxxer.hikari.HikariPoolMXBean pool = ((com.zaxxer.hikari.HikariDataSource) scratchDs).getHikariPoolMXBean();

            for (int i = 0; i < 3; i++) {
                assertThrows(IllegalArgumentException.class, prefixDao::listIntoAbstractCollection);
                assertEquals(0, pool.getActiveConnections(), "the prepared query's connection must be released after the failure");
            }
        } finally {
            ((com.zaxxer.hikari.HikariDataSource) scratchDs).close();
        }
    }

    public interface CustomWriteCacheDao extends CrudDao<UserAccount, Long, CustomWriteCacheDao> {
        // "reset" is not an update-method name prefix.
        @Query("UPDATE user_account SET age = :age WHERE last_name = :ln")
        int resetAgeByLastName(@com.landawn.abacus.jdbc.annotation.Bind("age") int age, @com.landawn.abacus.jdbc.annotation.Bind("ln") String ln)
                throws SQLException;

        // "get" is a query-method name prefix, but the SQL is an UPDATE.
        @Query("UPDATE user_account SET age = age + 1 WHERE last_name = :ln")
        int getAndIncrementAgeByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln) throws SQLException;
    }

    // Regression (thread-local DAO cache scope): whether a custom @Query method invalidated or used the cache was
    // decided only by its name prefix, so an UPDATE named "reset..." left stale cached query results behind, and an
    // UPDATE named "get..." was itself served from the cache on the second call without executing.
    @Test
    public void testLocalThreadCache_CustomWriteQueryClassifiedBySqlNotName() throws SQLException {
        final CustomWriteCacheDao writeDao = JdbcUtil.createDao(CustomWriteCacheDao.class, ds);
        final long id = dao.insert(newUser("CW1", "CustomWrite", 10));

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(10, writeDao.list(Filters.eq("lastName", "CustomWrite")).get(0).getAge());

            assertEquals(1, writeDao.resetAgeByLastName(20, "CustomWrite"));
            assertEquals(20, writeDao.list(Filters.eq("lastName", "CustomWrite")).get(0).getAge());

            assertEquals(1, writeDao.getAndIncrementAgeByLastName("CustomWrite"));
            assertEquals(1, writeDao.getAndIncrementAgeByLastName("CustomWrite"));
        }

        assertEquals(22, dao.getOrNull(id).getAge());
    }

    public interface LocalCacheProbeDao extends CrudDao<UserAccount, Long, LocalCacheProbeDao> {
        // "find" prefix makes this a query method for the thread-local DAO cache; a Stream result must never be cached.
        @Query("SELECT * FROM user_account WHERE last_name = :ln ORDER BY id")
        Stream<UserAccount> findStreamByLastName(@com.landawn.abacus.jdbc.annotation.Bind("ln") String ln);
    }

    // Regression (thread-local DAO cache scope):
    // 1. a query method returning a Stream was cached like any other result, so cloning the live stream for the
    //    cache failed (ParsingException with JSON serialization) or handed a consumed stream to the next caller;
    // 2. built-in generic methods such as list(Condition) declare List<T>, whose element type resolves to Object,
    //    so a JSON-serialized cache hit came back as a List of HashMaps (ClassCastException in the caller).
    @Test
    public void testLocalThreadCache_StreamNotCachedAndBuiltInListKeepsEntityType() throws SQLException {
        final LocalCacheProbeDao probeDao = JdbcUtil.createDao(LocalCacheProbeDao.class, ds);
        dao.insert(newUser("LC1", "LocalCache", 1));
        dao.insert(newUser("LC2", "LocalCache", 2));

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            try (Stream<UserAccount> first = probeDao.findStreamByLastName("LocalCache")) {
                assertEquals(2L, first.count());
            }

            try (Stream<UserAccount> second = probeDao.findStreamByLastName("LocalCache")) {
                assertEquals(2L, second.count());
            }

            final List<UserAccount> firstList = probeDao.list(Filters.eq("lastName", "LocalCache"));
            final List<UserAccount> cachedList = probeDao.list(Filters.eq("lastName", "LocalCache"));

            assertEquals(2, firstList.size());
            assertEquals(2, cachedList.size());
            assertEquals(UserAccount.class, ((List<?>) cachedList).get(0).getClass());
            assertEquals("LC1", cachedList.get(0).getFirstName());
            assertEquals("LC2", cachedList.get(1).getFirstName());
        }
    }

    // ---- Column mapping & long column alias resolution ----

    @Getter
    @Setter
    public static class MappedKeyBean {
        @Id
        @Column("SEQ_NO")
        private Long userId;
        @Column("DB_OTHER")
        private Long other;
    }

    @Getter
    @Setter
    public static class MappedComposite extends MappedKeyBean {
        @Id
        private Long part;
    }

    @Getter
    @Setter
    public static class MappedKey {
        private Long userId;
        private Long part;
    }

    private static final String LONG_AMOUNT_COLUMN = "a_very_long_physical_column_name_that_must_be_resolved_through_the_column_map_"
            + "even_when_its_mixed_case_spelling_exceeds_the_property_lookup_length_limit";

    @Getter
    @Setter
    @Table("amounts")
    public static class Amount {
        @Id
        private long id;
        private Long aB;
        @Column(LONG_AMOUNT_COLUMN)
        private Long total;
    }

    interface CheckedAmountDao extends CrudDao<Amount, Long, CheckedAmountDao> {
    }

    interface UncheckedAmountDao extends UncheckedCrudDao<Amount, Long, UncheckedAmountDao> {
    }

    @Nested
    class ColumnMappingTests {
        @Test
        void mappedIdsTakePrecedenceAndOtherGeneratedPropertiesAreIgnored() throws SQLException {
            final var single = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, MappedKeyBean.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
            final var composite = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, MappedComposite.class, NamingPolicy.SNAKE_CASE, EntityId.class)._1;
            final var bean = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, MappedComposite.class, NamingPolicy.SNAKE_CASE, MappedKey.class)._1;
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet results = statement.executeQuery("SELECT 11, 22, 33")) {
                assertTrue(results.next());
                assertEquals(11L, single.apply(results, List.of("USER_ID")));
                assertEquals(11L, single.apply(results, List.of("MappedKeyBean.userId")));
                assertNull(single.apply(results, List.of("other")));
                assertTrue(((EntityId) composite.apply(results, List.of("other"))).keySet().isEmpty());
                assertEquals(Long.valueOf(11), (Long) ((EntityId) composite.apply(results, List.of("USER_ID"))).get("userId"));
                final List<String> labels = List.of("userId", "SEQ_NO", "part");
                final EntityId id = (EntityId) composite.apply(results, labels);
                assertEquals(Long.valueOf(22), (Long) id.get("userId"));
                final MappedKey key = (MappedKey) bean.apply(results, labels);
                assertEquals(22L, key.getUserId());
                assertEquals(33L, key.getPart());
            }
        }

        @Test
        void expressionsUseJdbcResultTypesAndLongColumnAliasesUseMappedTypes() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE amounts(id BIGINT PRIMARY KEY, a DECIMAL(10,2), b DECIMAL(10,2), " + LONG_AMOUNT_COLUMN + " INTEGER)");
                statement.execute("INSERT INTO amounts VALUES(1, 10.50, 3.25, 41)");
                final CheckedAmountDao checked = JdbcUtil.createDao(CheckedAmountDao.class, source);
                final UncheckedAmountDao unchecked = JdbcUtil.createDao(UncheckedAmountDao.class, source);
                final var where = Filters.gt("id", 0);
                final String spelling = "A" + LONG_AMOUNT_COLUMN.substring(1);
                assertEquals(List.of(new BigDecimal("7.25")), checked.list("a - b", where));
                assertEquals(List.of(new BigDecimal("7.25")), unchecked.list("a - b", where));
                assertEquals(List.of(41L), checked.list(spelling, where));
                assertEquals(List.of(41L), unchecked.list(spelling, where));
                try (var stream = checked.stream(spelling, where)) {
                    assertEquals(List.of(41L), stream.toList());
                }
            }
        }
    }

    // ---- Lenient property-name spelling normalization on writes ----

    public interface SpellingPersonDao extends UncheckedCrudDao<SpellingPerson, Long, SpellingPersonDao> {
    }

    public interface CheckedSpellingPersonDao extends CrudDao<SpellingPerson, Long, CheckedSpellingPersonDao> {
    }

    static final AtomicLong NEXT_SPELLING_GENERATED_ID = new AtomicLong();

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface GeneratingSpellingPersonDao extends UncheckedCrudDao<SpellingPerson, Long, GeneratingSpellingPersonDao> {
        @Override
        default Long generateId() {
            return NEXT_SPELLING_GENERATED_ID.getAndIncrement();
        }
    }

    public interface AliasedSpellingDao extends UncheckedCrudDao<AliasedSpelling, Long, AliasedSpellingDao> {
    }

    @Table("psn_person")
    public static class SpellingPerson {
        @Id
        private Long id;
        private String firstName;
        private String code;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    @Table("psn_aliased")
    public static class AliasedSpelling {
        @Id
        private Long id;
        @Column("fname")
        private String firstName;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class PropNameSpellingTests {
        private static final List<String> SPELLINGS = List.of("FIRSTNAME", "first_name", "First_Name", "firstName");

        private final JdbcDataSource dataSource = new JdbcDataSource();
        private final AtomicInteger connectionCount = new AtomicInteger();
        private Connection keeper;
        private SpellingPersonDao personDao;
        private CheckedSpellingPersonDao checkedDao;
        private GeneratingSpellingPersonDao generatingDao;
        private AliasedSpellingDao aliasedDao;

        @BeforeAll
        void createDatabase() throws SQLException {
            dataSource.setURL("jdbc:h2:mem:dao_impl_prop_name_spelling_" + System.nanoTime());
            keeper = dataSource.getConnection();

            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE psn_person (id BIGINT GENERATED BY DEFAULT AS IDENTITY(START WITH 100) PRIMARY KEY,"
                        + " first_name VARCHAR(50), code VARCHAR(50), visits INT DEFAULT 0)");
                statement.execute("CREATE TABLE psn_aliased (id BIGINT PRIMARY KEY, fname VARCHAR(50), first_name VARCHAR(50))");
            }

            final DataSource countingDataSource = (DataSource) Proxy.newProxyInstance(DaoImplIntegrationTest.class.getClassLoader(),
                    new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
                        if ("getConnection".equals(method.getName())) {
                            connectionCount.incrementAndGet();
                        }

                        try {
                            return method.invoke(dataSource, args);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });

            personDao = JdbcUtil.createDao(SpellingPersonDao.class, countingDataSource);
            checkedDao = JdbcUtil.createDao(CheckedSpellingPersonDao.class, countingDataSource);
            generatingDao = JdbcUtil.createDao(GeneratingSpellingPersonDao.class, countingDataSource);
            aliasedDao = JdbcUtil.createDao(AliasedSpellingDao.class, countingDataSource);
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            if (keeper != null) {
                try (Statement statement = keeper.createStatement()) {
                    statement.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @BeforeEach
        void resetRows() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("DELETE FROM psn_person");
                statement.execute("DELETE FROM psn_aliased");
                statement.execute("INSERT INTO psn_person (id, first_name, code) VALUES (1, 'old-1', 'c1'), (2, 'old-2', 'c2')");
            }
        }

        private SpellingPerson person(final Long id, final String firstName, final String code) {
            final SpellingPerson person = new SpellingPerson();
            person.setId(id);
            person.setFirstName(firstName);
            person.setCode(code);
            return person;
        }

        private String row(final long id) throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT first_name || '/' || COALESCE(code, 'null') FROM psn_person WHERE id = ?")
                    .setLong(1, id)
                    .queryForString()
                    .orElse(null);
        }

        private String rowByFirstName(final String firstName) throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT first_name || '/' || COALESCE(code, 'null') FROM psn_person WHERE first_name = ?")
                    .setString(1, firstName)
                    .queryForString()
                    .orElse(null);
        }

        private String aliasedRow(final long id) throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT fname || '/' || COALESCE(first_name, 'null') FROM psn_aliased WHERE id = ?")
                    .setLong(1, id)
                    .queryForString()
                    .orElse(null);
        }

        @Test
        void insertAndSave_writeThePropertysColumnForEverySpelling() throws SQLException {
            for (final String spelling : SPELLINGS) {
                final Long id = personDao.insert(person(null, "ins-" + spelling, "ignored"), List.of(spelling));
                assertEquals("ins-" + spelling + "/null", row(id), spelling);

                final Long checkedId = checkedDao.insert(person(null, "cins-" + spelling, "ignored"), List.of(spelling));
                assertEquals("cins-" + spelling + "/null", row(checkedId), spelling);

                personDao.save(person(null, "save-" + spelling, "ignored"), List.of(spelling));
                assertEquals("save-" + spelling + "/null", rowByFirstName("save-" + spelling), spelling);

                checkedDao.save(person(null, "csave-" + spelling, "ignored"), List.of(spelling));
                assertEquals("csave-" + spelling + "/null", rowByFirstName("csave-" + spelling), spelling);
            }
        }

        @Test
        void batchInsertAndBatchSave_writeThePropertysColumnForEverySpelling() throws SQLException {
            for (final String spelling : SPELLINGS) {
                final List<Long> ids = personDao.batchInsert(List.of(person(null, "b1-" + spelling, "x"), person(null, "b2-" + spelling, "y")),
                        List.of(spelling, "CODE"));

                assertEquals(2, ids.size(), spelling);
                assertEquals("b1-" + spelling + "/x", row(ids.get(0)), spelling);
                assertEquals("b2-" + spelling + "/y", row(ids.get(1)), spelling);

                final List<Long> chunkedIds = checkedDao.batchInsert(List.of(person(null, "c1-" + spelling, "x"), person(null, "c2-" + spelling, "y")),
                        List.of(spelling), 1);
                assertEquals("c1-" + spelling + "/null", row(chunkedIds.get(0)), spelling);
                assertEquals("c2-" + spelling + "/null", row(chunkedIds.get(1)), spelling);

                personDao.batchSave(List.of(person(null, "s1-" + spelling, "x"), person(null, "s2-" + spelling, "y")), List.of(spelling));
                assertEquals("s1-" + spelling + "/null", rowByFirstName("s1-" + spelling), spelling);
                assertEquals("s2-" + spelling + "/null", rowByFirstName("s2-" + spelling), spelling);

                checkedDao.batchSave(List.of(person(null, "t1-" + spelling, "x")), List.of(spelling), 1);
                assertEquals("t1-" + spelling + "/null", rowByFirstName("t1-" + spelling), spelling);
            }
        }

        @Test
        void updates_writeThePropertysColumnForEverySpelling() throws SQLException {
            for (final String spelling : SPELLINGS) {
                assertEquals(1, personDao.update(person(1L, "upd-" + spelling, "ignored"), List.of(spelling)), spelling);
                assertEquals("upd-" + spelling + "/c1", row(1), spelling);

                assertEquals(1, checkedDao.update(person(1L, "cupd-" + spelling, "ignored"), List.of(spelling)), spelling);
                assertEquals("cupd-" + spelling + "/c1", row(1), spelling);

                assertEquals(1, personDao.update(person(null, "cond-" + spelling, "ignored"), List.of(spelling), Filters.eq("id", 2L)), spelling);
                assertEquals("cond-" + spelling + "/c2", row(2), spelling);

                assertEquals(1, checkedDao.update(person(null, "ccond-" + spelling, "ignored"), List.of(spelling), Filters.eq("id", 2L)), spelling);
                assertEquals("ccond-" + spelling + "/c2", row(2), spelling);

                assertEquals(2,
                        personDao.batchUpdate(List.of(person(1L, "bu1-" + spelling, "ignored"), person(2L, "bu2-" + spelling, "ignored")), List.of(spelling)),
                        spelling);
                assertEquals("bu1-" + spelling + "/c1", row(1), spelling);
                assertEquals("bu2-" + spelling + "/c2", row(2), spelling);

                assertEquals(2, checkedDao.batchUpdate(List.of(person(1L, "cb1-" + spelling, "ignored"), person(2L, "cb2-" + spelling, "ignored")),
                        List.of(spelling), 1), spelling);
                assertEquals("cb1-" + spelling + "/c1", row(1), spelling);
                assertEquals("cb2-" + spelling + "/c2", row(2), spelling);
            }
        }

        @Test
        void updateWithARawSetExpression_keepsTheExpressionAndResolvesTheOtherNames() throws SQLException {
            assertEquals(1, personDao.update(person(1L, "raw", "ignored"), List.of("FIRSTNAME", "visits = visits + 5")));
            assertEquals("raw/c1", row(1));
            assertEquals(5, JdbcUtil.prepareQuery(keeper, "SELECT visits FROM psn_person WHERE id = 1").queryForInt().orElseThrow());

            assertEquals(1, personDao.update(person(null, "raw-cond", "ignored"), List.of("visits = visits + 1", "first_name"), Filters.eq("id", 1L)));
            assertEquals("raw-cond/c1", row(1));
            assertEquals(6, JdbcUtil.prepareQuery(keeper, "SELECT visits FROM psn_person WHERE id = 1").queryForInt().orElseThrow());

            assertEquals(1, personDao.update(person(2L, "with-id", "ignored"), List.of("ID", "FIRSTNAME")));
            assertEquals("with-id/c2", row(2));
            assertEquals(1, personDao.batchUpdate(List.of(person(2L, "with-id-batch", "ignored")), List.of("ID", "first_name")));
            assertEquals("with-id-batch/c2", row(2));
        }

        @Test
        void insertNamingTheIdPropertyByAnotherSpelling_generatesTheId() throws SQLException {
            final List<String> idSpellings = List.of("id", "ID", "Id");

            for (int i = 0; i < idSpellings.size(); i++) {
                final String idSpelling = idSpellings.get(i);
                final long expectedId = 7000 + i * 10;
                NEXT_SPELLING_GENERATED_ID.set(expectedId);

                final SpellingPerson single = person(null, "gen-" + idSpelling, null);

                assertEquals(expectedId, generatingDao.insert(single, List.of(idSpelling, "firstName")), idSpelling);
                assertEquals(expectedId, single.getId(), idSpelling);
                assertEquals("gen-" + idSpelling + "/null", row(expectedId), idSpelling);

                final SpellingPerson first = person(null, "genb1-" + idSpelling, null);
                final SpellingPerson second = person(null, "genb2-" + idSpelling, null);

                assertEquals(List.of(expectedId + 1, expectedId + 2), generatingDao.batchInsert(List.of(first, second), List.of("FIRSTNAME", idSpelling)),
                        idSpelling);
                assertEquals("genb1-" + idSpelling + "/null", row(expectedId + 1), idSpelling);
                assertEquals("genb2-" + idSpelling + "/null", row(expectedId + 2), idSpelling);
            }

            NEXT_SPELLING_GENERATED_ID.set(9000);
            final Long assigned = generatingDao.insert(person(null, "not-generated", null), List.of("FIRSTNAME"));
            assertTrue(assigned != 9000, "the ID must come from the database: " + assigned);
            assertEquals(9000, NEXT_SPELLING_GENERATED_ID.get(), "generateId() must not be called");
        }

        @Test
        void unknownName_isRejectedBeforeAnySql() {
            final List<String> unknown = List.of("firstName", "noSuchProp");
            final List<SpellingPerson> none = new ArrayList<>();
            final List<SpellingPerson> one = List.of(person(1L, "x", "y"));
            final List<Executable> calls = List.of(() -> personDao.insert(person(null, "x", "y"), unknown),
                    () -> personDao.save(person(null, "x", "y"), unknown), () -> personDao.batchInsert(one, unknown),
                    () -> personDao.batchInsert(none, unknown), () -> personDao.batchSave(one, unknown), () -> personDao.batchSave(none, unknown),
                    () -> personDao.update(person(1L, "x", "y"), unknown), () -> personDao.update(person(1L, "x", "y"), unknown, Filters.eq("id", 1L)),
                    () -> personDao.batchUpdate(one, unknown), () -> personDao.batchUpdate(none, unknown),
                    () -> checkedDao.insert(person(null, "x", "y"), unknown), () -> checkedDao.batchInsert(none, unknown),
                    () -> checkedDao.batchSave(none, unknown), () -> checkedDao.batchUpdate(none, unknown));

            final int connectionsBefore = connectionCount.get();

            for (int i = 0; i < calls.size(); i++) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, calls.get(i), "call " + i);
                assertTrue(e.getMessage().contains("No property found with name: noSuchProp"), "call " + i + ": " + e.getMessage());
            }

            assertEquals(connectionsBefore, connectionCount.get(), "a rejected call must not obtain a connection");
        }

        @Test
        void callersNames_areNotModified() throws SQLException {
            final List<String> names = new ArrayList<>(Arrays.asList("FIRSTNAME", "CODE"));

            final Long id = personDao.insert(person(null, "kept", "k"), names);
            assertEquals("kept/k", row(id));
            assertEquals(1, personDao.update(person(id, "kept-2", "k2"), names));
            assertEquals("kept-2/k2", row(id));
            assertEquals(1, personDao.batchUpdate(List.of(person(id, "kept-3", "k3")), names));
            assertEquals("kept-3/k3", row(id));
            assertEquals(Arrays.asList("FIRSTNAME", "CODE"), names);
        }

        @Test
        void anotherSpellingOfAColumnMappedProperty_isWrittenToThePropertysColumn() throws SQLException {
            final AliasedSpelling aliased = new AliasedSpelling();
            aliased.setId(1L);
            aliased.setFirstName("v1");

            aliasedDao.insert(aliased, List.of("id", "first_name"));
            assertEquals("v1/null", aliasedRow(1));

            aliased.setFirstName("v2");
            assertEquals(1, aliasedDao.update(aliased, List.of("FIRSTNAME")));
            assertEquals("v2/null", aliasedRow(1));

            aliased.setFirstName("v3");
            assertEquals(1, aliasedDao.update(aliased, List.of("fname")));
            assertEquals("v3/null", aliasedRow(1));
            assertNull(JdbcUtil.prepareQuery(keeper, "SELECT first_name FROM psn_aliased WHERE id = 1").queryForString().orElse(null));
        }

        @Test
        void mapKeysUseTheMappedColumnForLiteralsExpressionsAndNulls() throws SQLException {
            JdbcUtil.executeUpdate(keeper, "INSERT INTO psn_aliased (id, fname, first_name) VALUES (1, 'original', 'keep')");
            final Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("first_name", "changed");

            assertEquals(1, aliasedDao.update(changes, 1L));
            assertEquals("changed/keep", aliasedRow(1));
            assertEquals(Map.of("first_name", "changed"), changes);

            assertEquals(1, aliasedDao.update("FIRSTNAME", Filters.expr("UPPER(fname)"), Filters.eq("id", 1L)));
            assertEquals("CHANGED/keep", aliasedRow(1));

            assertEquals(1, aliasedDao.update("first_name", null, 1L));
            assertNull(JdbcUtil.prepareQuery(keeper, "SELECT fname FROM psn_aliased WHERE id = 1").queryForString().get());
            assertEquals("keep", JdbcUtil.prepareQuery(keeper, "SELECT first_name FROM psn_aliased WHERE id = 1").queryForString().get());
        }

        @Test
        void checkedAndUncheckedMapUpdatesStillAcceptUnmappedDatabaseColumns() throws SQLException {
            assertEquals(1, checkedDao.update(Map.of("FIRSTNAME", "renamed", "visits", 9), Filters.eq("id", 1L)));
            assertEquals("renamed/c1", row(1));
            assertEquals(9, JdbcUtil.prepareQuery(keeper, "SELECT visits FROM psn_person WHERE id = 1").queryForInt().orElseThrow());

            assertEquals(1, personDao.update("FIRSTNAME", "again", 1L));
            assertEquals("again/c1", row(1));
        }

        @Test
        void conflictingMapKeysAreRejectedBeforePreparingTheUpdate() {
            final Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("firstName", null);
            changes.put("first_name", "other");

            final int before = connectionCount.get();
            assertThrows(IllegalArgumentException.class, () -> checkedDao.update(changes, 1L));
            assertThrows(IllegalArgumentException.class, () -> personDao.update(changes, Filters.eq("id", 1L)));
            assertEquals(before, connectionCount.get(), "a null value is still an assignment");
        }

        @Test
        void rawAssignmentsCannotRepeatTheSameColumn() {
            final SpellingPerson target = person(1L, "new", "code");
            final int before = connectionCount.get();
            for (final List<String> repeated : List.of(List.of("code", "code = 'duplicate'"), List.of("code = 'x'", "code = 'y'"),
                    List.of("first_name = 'duplicate'", "FIRSTNAME"), List.of("firstName", "firstName = 'duplicate'"))) {
                assertThrows(IllegalArgumentException.class, () -> personDao.update(target, repeated));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.update(target, repeated, Filters.eq("id", 1L)));
                assertThrows(IllegalArgumentException.class, () -> personDao.batchUpdate(List.of(), repeated));
            }
            assertThrows(IllegalArgumentException.class, () -> aliasedDao.batchUpdate(List.of(), List.of("firstName", "fname = 'duplicate'")));
            assertEquals(before, connectionCount.get());
        }

        @Test
        void rawAssignmentToADifferentPhysicalColumnStillWorks() throws SQLException {
            JdbcUtil.executeUpdate(keeper, "INSERT INTO psn_aliased (id, fname, first_name) VALUES (1, 'original', 'old')");
            final AliasedSpelling target = new AliasedSpelling();
            target.setId(1L);
            target.setFirstName("changed");
            assertEquals(1, aliasedDao.update(target, List.of("firstName", "first_name = 'other'")));
            assertEquals("changed/other", aliasedRow(1));
        }

        @Test
        void duplicateWriteNamesAreRejectedEvenForEmptyBatches() {
            final SpellingPerson target = person(1L, "new", "code");
            final List<SpellingPerson> none = List.of();
            final int before = connectionCount.get();

            for (final List<String> repeated : List.of(List.of("firstName", "firstName"), List.of("first_name", "FIRSTNAME"))) {
                assertThrows(IllegalArgumentException.class, () -> personDao.insert(target, repeated));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.save(target, repeated));
                assertThrows(IllegalArgumentException.class, () -> personDao.batchSave(none, repeated));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.batchInsert(none, repeated));
                assertThrows(IllegalArgumentException.class, () -> personDao.update(target, repeated));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.update(target, repeated, Filters.eq("id", 1L)));
                assertThrows(IllegalArgumentException.class, () -> personDao.batchUpdate(none, repeated));
            }

            assertEquals(before, connectionCount.get(), "validation must precede statement preparation");
        }
    }

    // ---- Unmapped property names rejected on write overloads ----

    @Table("pu_item")
    public static class PuItem {
        @Id
        private long id;
        private String firstName;
        @Transient
        private String scratch;
        @JoinedBy("id=itemId")
        private List<PuPart> parts;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getScratch() {
            return scratch;
        }

        public void setScratch(final String scratch) {
            this.scratch = scratch;
        }

        public List<PuPart> getParts() {
            return parts;
        }

        public void setParts(final List<PuPart> parts) {
            this.parts = parts;
        }
    }

    @Table("pu_part")
    public static class PuPart {
        @Id
        private long id;
        private long itemId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getItemId() {
            return itemId;
        }

        public void setItemId(final long itemId) {
            this.itemId = itemId;
        }
    }

    public interface PuItemDao extends CrudDao<PuItem, Long, PuItemDao> {
    }

    @Nested
    class PropNamesUnmappedPropertyTests {
        private JdbcDataSource h2Ds;

        @BeforeEach
        void setUp() throws SQLException {
            h2Ds = new JdbcDataSource();
            h2Ds.setURL("jdbc:h2:mem:prop_names_unmapped_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = h2Ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE pu_item (id BIGINT PRIMARY KEY, first_name VARCHAR(50), scratch VARCHAR(50), parts VARCHAR(50))");
                st.execute("INSERT INTO pu_item (id, first_name, scratch, parts) VALUES (1, 'f', 's', 'p')");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            try (Connection conn = h2Ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private long rowCount() throws SQLException {
            try (Connection conn = h2Ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM pu_item")) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }

        @Test
        void writesNamingUnmappedPropertiesAreRejected() throws SQLException {
            final PuItemDao itemDao = JdbcUtil.createDao(PuItemDao.class, h2Ds);
            final PuItem item = new PuItem();
            item.setId(2L);
            item.setFirstName("n");
            item.setScratch("x");

            assertThrows(IllegalArgumentException.class, () -> itemDao.save(item, List.of("id", "scratch")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.insert(item, List.of("id", "parts")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.batchSave(List.of(item), List.of("id", "scratch")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.batchInsert(List.of(item), List.of("id", "scratch")));
            assertEquals(1, rowCount());

            final PuItem stored = itemDao.get(1L).orElseThrow();
            assertThrows(IllegalArgumentException.class, () -> itemDao.update(stored, List.of("scratch")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.update(stored, List.of("parts"), Filters.eq("id", 1L)));
            assertThrows(IllegalArgumentException.class, () -> itemDao.batchUpdate(List.of(stored), List.of("scratch")));
        }

        @Test
        void batchOverloadsRejectUnmappedPropertyWithoutEntities() {
            final PuItemDao itemDao = JdbcUtil.createDao(PuItemDao.class, h2Ds);

            assertThrows(IllegalArgumentException.class, () -> itemDao.batchSave(List.of(), List.of("scratch")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.batchInsert(List.of(), List.of("parts")));
            assertThrows(IllegalArgumentException.class, () -> itemDao.batchUpdate(List.of(), List.of("scratch")));
        }
    }

    // ---- Upsert edge cases (nullable composite IDs, generated identities, ordinal enum IDs) ----

    @Table("nullable_row")
    public static class UpsertNullableRow {
        @Id
        private Long tenantId;
        @Id
        private Long rowId;
        private String matchKey;
        private String payload;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }

        public String getMatchKey() {
            return matchKey;
        }

        public void setMatchKey(final String matchKey) {
            this.matchKey = matchKey;
        }

        public String getPayload() {
            return payload;
        }

        public void setPayload(final String payload) {
            this.payload = payload;
        }
    }

    public interface UpsertNullableDao extends CrudDao<UpsertNullableRow, EntityId, UpsertNullableDao> {
    }

    public interface UncheckedUpsertNullableDao extends UncheckedCrudDao<UpsertNullableRow, EntityId, UncheckedUpsertNullableDao> {
    }

    public interface PlainUpsertNullableDao extends Dao<UpsertNullableRow, PlainUpsertNullableDao> {
    }

    public interface UncheckedPlainUpsertNullableDao extends UncheckedDao<UpsertNullableRow, UncheckedPlainUpsertNullableDao> {
    }

    @Table("identity_row")
    public static class UpsertIdentityRow {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface UpsertIdentityDao extends CrudDao<UpsertIdentityRow, Long, UpsertIdentityDao> {
    }

    public interface PlainUpsertIdentityDao extends Dao<UpsertIdentityRow, PlainUpsertIdentityDao> {
    }

    public interface UncheckedPlainUpsertIdentityDao extends UncheckedDao<UpsertIdentityRow, UncheckedPlainUpsertIdentityDao> {
    }

    public enum UpsertLevel {
        LOW, MID, HIGH
    }

    @Table("ordinal_row")
    public static class UpsertOrdinalRow {
        @Id
        @com.landawn.abacus.annotation.Type(enumerated = com.landawn.abacus.util.EnumType.ORDINAL)
        private UpsertLevel level;
        private String name;

        public UpsertLevel getLevel() {
            return level;
        }

        public void setLevel(final UpsertLevel level) {
            this.level = level;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface UpsertOrdinalDao extends CrudDao<UpsertOrdinalRow, UpsertLevel, UpsertOrdinalDao> {
    }

    @Table("id_only_row")
    public static class IdOnlyRow {
        @Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    public interface IdOnlyDao extends CrudDao<IdOnlyRow, Long, IdOnlyDao> {
    }

    @Nested
    class UpsertTests {
        private JdbcDataSource h2Ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            h2Ds = new JdbcDataSource();
            h2Ds.setURL("jdbc:h2:mem:upsert_regression_" + UUID.randomUUID());
            keeper = h2Ds.getConnection();
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private void execute(final String sql) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(sql);
            }
        }

        private CrudDao<UpsertNullableRow, EntityId, ?> nullableDao(final boolean unchecked) {
            return unchecked ? JdbcUtil.createDao(UncheckedUpsertNullableDao.class, h2Ds) : JdbcUtil.createDao(UpsertNullableDao.class, h2Ds);
        }

        private UpsertNullableRow row(final Long tenant, final Long id, final String key, final String payload) {
            final UpsertNullableRow row = new UpsertNullableRow();
            row.setTenantId(tenant);
            row.setRowId(id);
            row.setMatchKey(key);
            row.setPayload(payload);
            return row;
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void singleUpsertKeepsOriginalMatchEvenWhenAMatchPropertyChanges(final boolean unchecked) throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT, row_id BIGINT, match_key VARCHAR UNIQUE, payload VARCHAR, UNIQUE(tenant_id,row_id))");
            execute("INSERT INTO nullable_row VALUES(1,NULL,'a','old-a'),(1,NULL,'b','old-b')");
            final CrudDao<UpsertNullableRow, EntityId, ?> localDao = nullableDao(unchecked);

            localDao.upsert(row(1L, null, "renamed", "new-a"), Filters.eq("matchKey", "a"));

            assertEquals("new-a", localDao.findOnlyOne(Filters.eq("matchKey", "renamed")).get().getPayload());
            assertEquals("old-b", localDao.findOnlyOne(Filters.eq("matchKey", "b")).get().getPayload());
            assertEquals(2, localDao.count(Filters.expr("1 = 1")));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void plainDaoUpsertOfANullIdRowUpdatesOnlyTheMatchedRow(final boolean unchecked) throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT, row_id BIGINT, match_key VARCHAR, payload VARCHAR)");
            execute("INSERT INTO nullable_row VALUES(1,NULL,'a','old-a'),(1,NULL,'b','old-b')");
            final Dao<UpsertNullableRow, ?> localDao = unchecked ? JdbcUtil.createDao(UncheckedPlainUpsertNullableDao.class, h2Ds)
                    : JdbcUtil.createDao(PlainUpsertNullableDao.class, h2Ds);

            localDao.upsert(row(1L, null, "a", "new-a"), List.of("matchKey"));

            assertEquals(List.of("a/new-a", "b/old-b"),
                    localDao.list(Filters.expr("1 = 1 ORDER BY match_key")).stream().map(it -> it.getMatchKey() + "/" + it.getPayload()).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchUpsertKeepsMatchPropertiesForRowsSharingAnAllNullId(final boolean unchecked) throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT, row_id BIGINT, match_key VARCHAR UNIQUE, payload VARCHAR, UNIQUE(tenant_id,row_id))");
            execute("INSERT INTO nullable_row VALUES(NULL,NULL,'a','old-a'),(NULL,NULL,'b','old-b'),(1,2,'c','old-c')");
            final CrudDao<UpsertNullableRow, EntityId, ?> localDao = nullableDao(unchecked);

            final List<UpsertNullableRow> result = localDao
                    .batchUpsert(List.of(row(null, null, "a", "new-a"), row(1L, 2L, "c", "new-c"), row(2L, 3L, "d", "new-d")), List.of("matchKey"), 1);

            assertEquals(List.of("a", "c", "d"), result.stream().map(UpsertNullableRow::getMatchKey).toList());
            assertEquals(List.of("new-a", "old-b", "new-c", "new-d"),
                    localDao.list(Filters.expr("1 = 1 ORDER BY match_key")).stream().map(UpsertNullableRow::getPayload).toList());
        }

        @Test
        void nullableUpsertsNeverAssignTheGeneratedIdComponent() throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT, row_id BIGINT GENERATED ALWAYS AS IDENTITY, match_key VARCHAR UNIQUE, payload VARCHAR)");
            execute("INSERT INTO nullable_row(tenant_id,match_key,payload) VALUES(NULL,'a','old')");
            final UpsertNullableDao localDao = JdbcUtil.createDao(UpsertNullableDao.class, h2Ds);

            localDao.upsert(row(null, null, "a", "single"), Filters.eq("matchKey", "a"));
            localDao.batchUpsert(List.of(row(null, null, "a", "batch")), List.of("matchKey"));

            final UpsertNullableRow saved = localDao.findOnlyOne(Filters.eq("matchKey", "a")).get();
            assertEquals(1L, saved.getRowId());
            assertNull(saved.getTenantId());
            assertEquals("batch", saved.getPayload());
        }

        @Test
        void ordinaryUpsertNeverAssignsAGeneratedIdentity() throws SQLException {
            execute("CREATE TABLE identity_row(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            execute("INSERT INTO identity_row(name) VALUES('old')");
            final UpsertIdentityDao localDao = JdbcUtil.createDao(UpsertIdentityDao.class, h2Ds);
            final UpsertIdentityRow row = new UpsertIdentityRow();
            row.setId(1L);
            row.setName("new");

            localDao.upsert(row);

            assertEquals("new", localDao.get(1L).get().getName());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void plainDaoUpsertNeverAssignsAGeneratedIdentity(final boolean unchecked) throws SQLException {
            execute("CREATE TABLE identity_row(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            execute("INSERT INTO identity_row(name) VALUES('old')");
            final Dao<UpsertIdentityRow, ?> localDao = unchecked ? JdbcUtil.createDao(UncheckedPlainUpsertIdentityDao.class, h2Ds)
                    : JdbcUtil.createDao(PlainUpsertIdentityDao.class, h2Ds);
            final UpsertIdentityRow row = new UpsertIdentityRow();
            row.setId(1L);
            row.setName("new");

            localDao.upsert(row, Filters.eq("name", "old"));

            assertEquals("new", localDao.findOnlyOne(Filters.eq("id", 1L)).get().getName());
        }

        @Test
        void upsertPreservesTheIdsDeclaredBindingType() throws SQLException {
            execute("CREATE TABLE ordinal_row(level INT PRIMARY KEY, name VARCHAR)");
            execute("INSERT INTO ordinal_row VALUES(1,'old')");
            final UpsertOrdinalDao localDao = JdbcUtil.createDao(UpsertOrdinalDao.class, h2Ds);
            final UpsertOrdinalRow row = new UpsertOrdinalRow();
            row.setLevel(UpsertLevel.MID);
            row.setName("new");

            localDao.upsert(row, Filters.eq("name", "old"));

            assertEquals("new", localDao.get(UpsertLevel.MID).get().getName());
            assertEquals(1, localDao.count(Filters.expr("1 = 1")));
        }

        @Test
        void idOnlyNullableUpsertsRemainNoOps() throws SQLException {
            execute("CREATE TABLE id_only_row(id BIGINT)");
            execute("INSERT INTO id_only_row VALUES(NULL)");
            final IdOnlyDao localDao = JdbcUtil.createDao(IdOnlyDao.class, h2Ds);

            assertNull(localDao.upsert(new IdOnlyRow()).getId());
            assertNull(localDao.batchUpsert(List.of(new IdOnlyRow())).get(0).getId());
            assertEquals(1, localDao.count(Filters.expr("1 = 1")));
        }
    }
}
