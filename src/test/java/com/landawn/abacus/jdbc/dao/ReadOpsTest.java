package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.OptionalInt;

/**
 * Tests for {@link ReadOps}: {@code notExists}, {@code queryFor*}, {@code list}, {@code stream},
 * {@code paginate}, {@code foreach}, single-property overload dispatch, and {@code selectPropNames} validation.
 */
public class ReadOpsTest extends TestBase {

    private static TestDao newDao() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        return dao;
    }

    private static JdbcDataSource people() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:read_ops_types_" + System.nanoTime());
        return ds;
    }

    private static void insertPerson(final JdbcDataSource ds) throws SQLException {
        JdbcUtil.executeUpdate(ds, "CREATE TABLE read_ops_person (id BIGINT PRIMARY KEY, age INT, score INT)");
        JdbcUtil.executeUpdate(ds, "INSERT INTO read_ops_person (id, age, score) VALUES (1, NULL, NULL)");
    }

    // ==================== exists / notExists ====================

    @Test
    public void testCount_DeclaresArithmeticException() throws NoSuchMethodException {
        assertTrue(Arrays.asList(ReadOps.class.getDeclaredMethod("count", Condition.class).getExceptionTypes()).contains(ArithmeticException.class),
                "ReadOps.count(Condition) must declare ArithmeticException");
    }

    @Test
    public void testNotExists_NegatesExists() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        when(dao.exists(cond)).thenReturn(true, false);

        assertFalse(dao.notExists(cond));
        assertTrue(dao.notExists(cond));
    }

    // ==================== queryForSingleValue / queryForUniqueValue ====================

    @Test
    public void targetTypeControlsSqlNullButMissingRowsAlwaysHaveEmptyResults() throws SQLException {
        final JdbcDataSource ds = people();
        try (Connection keepAlive = ds.getConnection()) {
            insertPerson(ds);
            final Condition match = Filters.eq("id", 1L);
            final Condition missing = Filters.eq("id", 2L);

            for (final ReadOps<ReadOpsPerson, ?> dao : List.of(JdbcUtil.createDao(PersonDao.class, ds), JdbcUtil.createDao(UncheckedPersonDao.class, ds))) {
                assertEquals(Nullable.of(null), dao.queryForSingleValue("score", match, Integer.class));
                assertEquals(Nullable.of(0), dao.queryForSingleValue("score", match, int.class));
                assertEquals(Nullable.of(OptionalInt.empty()), dao.queryForSingleValue("score", match, OptionalInt.class));
                assertEquals(Nullable.empty(), dao.queryForSingleValue("score", missing, OptionalInt.class));
                assertEquals(Nullable.of(null), dao.queryForUniqueValue("score", match, Integer.class));
                assertEquals(Nullable.of(0), dao.queryForUniqueValue("score", match, int.class));
                assertEquals(Nullable.of(OptionalInt.empty()), dao.queryForUniqueValue("score", match, OptionalInt.class));
                assertEquals(Nullable.empty(), dao.queryForUniqueValue("score", missing, OptionalInt.class));
            }
        }
    }

    // ==================== list ====================

    @Test
    public void testList_SingleProp_ForwardsSingletonSelectListAndTypedMapper() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> expected = List.of("alice");
        Mockito.doReturn(expected).when(dao).list(anyList(), same(cond), ArgumentMatchers.<Jdbc.RowMapper<?>> any());

        assertSame(expected, dao.list("name", cond));

        @SuppressWarnings({ "unchecked", "rawtypes" })
        final ArgumentCaptor<Jdbc.RowMapper<?>> mapperCaptor = ArgumentCaptor.forClass((Class) Jdbc.RowMapper.class);
        verify(dao).list(eq(List.of("name")), same(cond), mapperCaptor.capture());

        // The property "name" is a String, so the mapper reads column 1 as a String.
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("alice");
        when(rs.getObject(1)).thenReturn("alice");
        assertEquals("alice", mapperCaptor.getValue().apply(rs));
    }

    @Test
    public void testList_SingleProp_ValidatesBeforeDelegating() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final Jdbc.RowFilter rowFilter = rs -> true;

        assertThrows(IllegalArgumentException.class, () -> dao.list("", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.list((String) null, cond));
        assertThrows(IllegalArgumentException.class, () -> dao.list("name", (Condition) null));
        assertThrows(IllegalArgumentException.class, () -> dao.list("name", cond, (Jdbc.RowMapper<String>) null));
        assertThrows(IllegalArgumentException.class, () -> dao.list("name", (Condition) null, rowMapper));
        assertThrows(IllegalArgumentException.class, () -> dao.list("name", cond, (Jdbc.RowFilter) null, rowMapper));
        assertThrows(IllegalArgumentException.class, () -> dao.list("name", cond, rowFilter, (Jdbc.RowMapper<String>) null));
        assertThrows(IllegalArgumentException.class, () -> dao.list("", cond, rowFilter, rowMapper));

        verify(dao, never()).list(anyList(), any(Condition.class), ArgumentMatchers.<Jdbc.RowMapper<?>> any());
        verify(dao, never()).list(anyList(), any(Condition.class), any(Jdbc.RowFilter.class), ArgumentMatchers.<Jdbc.RowMapper<?>> any());
    }

    @Test
    public void testList_SinglePropWithFilterAndMapper_ForwardsSingletonSelectList() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final Jdbc.RowFilter rowFilter = rs -> true;
        final List<String> expected = List.of("x");

        Mockito.doReturn(expected).when(dao).list(eq(List.of("name")), same(cond), same(rowFilter), same(rowMapper));

        assertSame(expected, dao.list("name", cond, rowFilter, rowMapper));
    }

    // ==================== stream ====================

    @Test
    public void testStream_SingleProp_ForwardsSingletonSelectListAndTypedMapper() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        @SuppressWarnings("unchecked")
        final Stream<Object> expected = Mockito.mock(Stream.class);
        Mockito.doReturn(expected).when(dao).stream(anyList(), same(cond), ArgumentMatchers.<Jdbc.RowMapper<?>> any());

        assertSame(expected, dao.stream("unknownProp", cond));

        @SuppressWarnings({ "unchecked", "rawtypes" })
        final ArgumentCaptor<Jdbc.RowMapper<?>> mapperCaptor = ArgumentCaptor.forClass((Class) Jdbc.RowMapper.class);
        verify(dao).stream(eq(List.of("unknownProp")), same(cond), mapperCaptor.capture());

        // An unknown property falls back to a plain column-1 object read.
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(42);
        assertEquals(42, mapperCaptor.getValue().apply(rs));
    }

    @Test
    public void testStream_SingleProp_ValidatesBeforeDelegating() {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final Jdbc.RowFilter rowFilter = rs -> true;

        assertThrows(IllegalArgumentException.class, () -> dao.stream("", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.stream("name", (Condition) null));
        assertThrows(IllegalArgumentException.class, () -> dao.stream("name", cond, (Jdbc.RowMapper<String>) null));
        assertThrows(IllegalArgumentException.class, () -> dao.stream("name", cond, (Jdbc.RowFilter) null, rowMapper));
        assertThrows(IllegalArgumentException.class, () -> dao.stream("name", cond, rowFilter, (Jdbc.RowMapper<String>) null));

        verify(dao, never()).stream(anyList(), any(Condition.class), ArgumentMatchers.<Jdbc.RowMapper<?>> any());
        verify(dao, never()).stream(anyList(), any(Condition.class), any(Jdbc.RowFilter.class), ArgumentMatchers.<Jdbc.RowMapper<?>> any());
    }

    // ==================== paginate ====================

    @Test
    public void keysetPaginationExampleUsesTheLastRowOfEachPage() throws SQLException {
        final JdbcDataSource ds = people();
        try (Connection keepAlive = ds.getConnection()) {
            insertPerson(ds);
            JdbcUtil.executeUpdate(ds, "INSERT INTO read_ops_person (id) VALUES (3), (7), (9), (10)");
            final PersonDao dao = JdbcUtil.createDao(PersonDao.class, ds);

            final List<Long> ids = new ArrayList<>();
            try (Stream<Dataset> pages = dao.paginate(List.of("id", "age"), Filters.expr("id > ? ORDER BY id"), 2,
                    (query, previous) -> query.setLong(1, previous == null ? 0L : previous.<Number> get(previous.size() - 1, 0).longValue()))) {
                pages.forEach(page -> {
                    for (int i = 0; i < page.size(); i++) {
                        ids.add(page.<Number> get(i, 0).longValue());
                    }
                });
            }
            assertEquals(List.of(1L, 3L, 7L, 9L, 10L), ids);
        }
    }

    @Test
    public void testPaginate_ContravariantSetterAndEagerDialectDetection() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:read_ops_paginate_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE select_row (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            stmt.execute("INSERT INTO select_row VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        }
        final SelectRowDao dao = JdbcUtil.createDao(SelectRowDao.class, ds);

        final Jdbc.BiParametersSetter<PreparedQuery, Object> objectSetter = (q, prev) -> {
            final long cursor = prev instanceof final Dataset d ? d.<Number> get(d.size() - 1, 0).longValue() : 0L;
            q.setLong(1, cursor);
        };
        try (Stream<Dataset> s1 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, objectSetter);
             Stream<Dataset> s2 = dao.paginate(List.of("id", "name"), Filters.expr("id > ? ORDER BY id"), 2, objectSetter)) {
            assertEquals(2, s1.toList().size());
            assertEquals(2, s2.toList().size());
        }

        final Jdbc.BiParametersSetter<PreparedQuery, Collection<String>> collectionSetter = (q, prev) -> q.setLong(1, prev == null ? 0L : 999L);
        try (Stream<List<String>> s3 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, collectionSetter,
                Jdbc.ResultExtractor.toList(rs -> rs.getString("name")));
             Stream<List<String>> s4 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, collectionSetter,
                     (rs, labels) -> rs.next() ? List.of(rs.getString(labels.get(1))) : List.of())) {
            assertEquals(1, s3.toList().size());
            assertEquals(1, s4.toList().size());
        }

        // Eager dialect detection surfaces connection failure (CannotGetJdbcConnectionException with Spring on
        // classpath) and SQL metadata failure (UncheckedSQLException) before stream consumption.
        final DataSource failingDs = mock(DataSource.class);
        doAnswer(inv -> {
            throw new SQLException("boom");
        }).when(failingDs).getConnection();
        final SelectRowDao failingDao = JdbcUtil.createDao(SelectRowDao.class, failingDs);
        final Jdbc.BiParametersSetter<PreparedQuery, Dataset> noop = (q, prev) -> {
        };
        assertThrows(CannotGetJdbcConnectionException.class, () -> failingDao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 10, noop));
        assertThrows(CannotGetJdbcConnectionException.class, () -> failingDao.paginate(List.of("id // note"), Filters.orderBy("id"), 10, noop));

        final DataSource badMetaDs = mock(DataSource.class);
        final Connection badMetaConn = mock(Connection.class);
        doReturn(badMetaConn).when(badMetaDs).getConnection();
        doAnswer(inv -> {
            throw new SQLException("meta-boom");
        }).when(badMetaConn).getMetaData();
        final SelectRowDao badMetaDao = JdbcUtil.createDao(SelectRowDao.class, badMetaDs);
        assertThrows(UncheckedSQLException.class, () -> badMetaDao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 10, noop));
        assertThrows(UncheckedSQLException.class, () -> badMetaDao.paginate(List.of("id // note"), Filters.orderBy("id"), 10, noop));
    }

    // ==================== foreach & typed property reads ====================

    // Pins the documented value typing of the single-property list/stream and the foreach defaults on a real DAO: a
    // property's column is read with the property's type (SQL NULL of a primitive property as its default), any other
    // select item with JdbcUtil.getColumnValue.
    @Test
    public void testSingleProp_ListStreamAndForeach_ReadWithPropertyTypes() throws SQLException {
        final JdbcDataSource ds = people();
        try (Connection keepAlive = ds.getConnection()) {
            insertPerson(ds);

            final PersonDao dao = JdbcUtil.createDao(PersonDao.class, ds);
            final UncheckedPersonDao uncheckedDao = JdbcUtil.createDao(UncheckedPersonDao.class, ds);
            final Condition cond = Filters.eq("id", 1L);

            assertEquals(List.of(0), dao.list("age", cond));
            assertEquals(Collections.singletonList(null), dao.list("score", cond));
            assertEquals(List.of(0), uncheckedDao.list("age", cond));
            assertEquals(List.of(1L), dao.list("COUNT(*)", cond));

            try (Stream<Object> ages = dao.stream("age", cond)) {
                assertEquals(List.of(0), ages.toList());
            }

            final List<Object> values = new ArrayList<>();
            dao.foreach(List.of("age", "score"), cond, row -> values.addAll(row.toList()));
            uncheckedDao.foreach(List.of("age", "score"), cond, row -> values.addAll(row.toList()));
            assertEquals(Arrays.asList(0, null, 0, null), values);
        }
    }

    @Test
    public void testForeach_ValidatesBeforeDelegating() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Consumer<DisposableObjArray> consumer = row -> {
        };

        assertThrows(IllegalArgumentException.class, () -> dao.foreach((Condition) null, consumer));
        assertThrows(IllegalArgumentException.class, () -> dao.foreach(cond, (Consumer<DisposableObjArray>) null));
        assertThrows(IllegalArgumentException.class, () -> dao.foreach(List.of("name"), null, consumer));
        assertThrows(IllegalArgumentException.class, () -> dao.foreach(List.of("name"), cond, null));

        verify(dao, never()).forEach(any(Condition.class), any(Jdbc.RowConsumer.class));
        verify(dao, never()).forEach(anyList(), any(Condition.class), any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testForeach_NullSelectPropNames_IsForwardedAsSelectAll() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Consumer<DisposableObjArray> consumer = row -> {
        };
        Mockito.doNothing().when(dao).forEach(ArgumentMatchers.<List<String>> isNull(), same(cond), any(Jdbc.RowConsumer.class));

        dao.foreach(null, cond, consumer);

        verify(dao).forEach(ArgumentMatchers.<List<String>> isNull(), same(cond), any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testForeach_NullTargetEntityClassFallsBackCleanly() throws SQLException {
        final TestDao checkedDao = mock(TestDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(checkedDao).targetEntityClass();

        final Condition cond = Filters.eq("id", 1L);
        checkedDao.foreach(cond, row -> {
        });
        checkedDao.foreach(List.of("name"), cond, row -> {
        });
        verify(checkedDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
        verify(checkedDao).forEach(eq(List.of("name")), eq(cond), any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testDisposableRowConsumerAndForeachAgainstResultSetForNonBeanTargetEntityClass() throws SQLException {
        final StringDao checkedStringDao = mock(StringDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(checkedStringDao).targetEntityClass();

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:non_bean_foreach_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 'hello' AS val")) {
            // Direct DaoUtil.disposableRowConsumer execution against a real ResultSet.
            final List<Object> directCaptured = new ArrayList<>();
            final Jdbc.RowConsumer directConsumer = DaoUtil.disposableRowConsumer(checkedStringDao, row -> directCaptured.add(row.get(0)));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                directConsumer.accept(rs);
            }
            assertEquals(List.of("hello"), directCaptured);

            // ReadOps.foreach (both 2-arg and 3-arg) passing RowConsumer executed against a real ResultSet.
            final Condition cond = Filters.alwaysTrue();
            final List<Object> checkedCaptured = new ArrayList<>();
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(checkedStringDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(2);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(checkedStringDao).forEach(eq(List.of("val")), eq(cond), any(Jdbc.RowConsumer.class));

            checkedStringDao.foreach(cond, row -> checkedCaptured.add(row.get(0)));
            checkedStringDao.foreach(List.of("val"), cond, row -> checkedCaptured.add(row.get(0)));
            assertEquals(List.of("hello", "hello"), checkedCaptured);
        }
    }

    // ==================== Single-Property Overload Dispatch ====================

    /**
     * {@code list(singleSelectPropName, cond)} and {@code stream(singleSelectPropName, cond)} dispatch through the
     * three-argument single-property overload so a DAO interface overriding that overload is honored.
     */
    @Nested
    class SinglePropDispatchTests {
        private static final Condition ALL = Filters.gt("id", 0L);

        private JdbcDataSource ds;

        @BeforeEach
        void setUp() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:single_prop_dispatch_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE spd_row (id BIGINT PRIMARY KEY, code VARCHAR(20))");
                st.execute("INSERT INTO spd_row (id, code) VALUES (1, 'a'), (2, 'b')");
            }
        }

        // WHY: DB_CLOSE_DELAY=-1 keeps the uniquely named in-memory database for the life of the JVM; without the
        // shutdown every test invocation left one behind.
        @AfterEach
        void tearDown() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void twoArgumentOverloadsUseTheOverriddenThreeArgumentOverload(final boolean unchecked) throws SQLException {
            final ReadOps<SpdRow, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedOverridingDao.class, ds) : JdbcUtil.createDao(OverridingDao.class, ds);

            assertEquals(List.of("list-override:code"), dao.list("code", ALL));

            try (Stream<Object> s = dao.stream("code", ALL)) {
                assertEquals(List.of("stream-override:code"), s.toList());
            }
        }

        // The argument checks of the two-argument overloads still come first: the override is not reached.
        @Test
        void validationPrecedesTheOverride() {
            final OverridingDao checked = JdbcUtil.createDao(OverridingDao.class, ds);
            final UncheckedOverridingDao unchecked = JdbcUtil.createDao(UncheckedOverridingDao.class, ds);

            assertThrows(IllegalArgumentException.class, () -> checked.list(" ", ALL));
            assertThrows(IllegalArgumentException.class, () -> checked.list("code", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> checked.stream((String) null, ALL));
            assertThrows(IllegalArgumentException.class, () -> checked.stream("code", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> unchecked.list("", ALL));
            assertThrows(IllegalArgumentException.class, () -> unchecked.list("code", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> unchecked.stream(" ", ALL));
        }

        // Without an override the values are read from the database as before.
        @Test
        void withoutOverride_valuesAreReadFromTheDatabase() throws SQLException {
            final PlainDao checked = JdbcUtil.createDao(PlainDao.class, ds);
            final UncheckedPlainDao unchecked = JdbcUtil.createDao(UncheckedPlainDao.class, ds);

            assertEquals(List.of("a", "b"), checked.<String> list("code", ALL).stream().sorted().toList());
            assertEquals(List.of("a", "b"), unchecked.<String> list("code", ALL).stream().sorted().toList());

            try (Stream<String> s = checked.stream("code", ALL)) {
                assertEquals(List.of("a", "b"), s.sorted().toList());
            }

            try (Stream<String> s = unchecked.stream("code", ALL)) {
                assertEquals(List.of("a", "b"), s.sorted().toList());
            }
        }
    }

    // ==================== selectPropNames Validation ====================

    /**
     * The by-condition reads taking {@code selectPropNames} reject a {@code null}, empty or blank element with
     * {@code IllegalArgumentException}, as their javadoc states.
     */
    @Nested
    class SelectPropNamesValidationTests {
        private JdbcDataSource ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:select_prop_names_" + UUID.randomUUID());
            keeper = ds.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE select_row(id BIGINT PRIMARY KEY, name VARCHAR)");
                stmt.execute("INSERT INTO select_row VALUES(1,'a'),(2,'b')");
            }
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private List<SelectCall> readCalls(final ReadOps<SelectRow, ?> dao) {
            final Condition cond = Filters.eq("id", 1L);
            final Condition ordered = Filters.expr("1 = 1 ORDER BY id");
            final Jdbc.RowMapper<Long> rowMapper = rs -> rs.getLong(1);
            final Jdbc.BiRowMapper<Long> biRowMapper = (rs, labels) -> rs.getLong(1);
            final Consumer<DisposableObjArray> rowConsumer = row -> {
            };
            final List<SelectCall> calls = new ArrayList<>();

            calls.add(names -> dao.findFirst(names, cond));
            calls.add(names -> dao.findFirst(names, cond, rowMapper));
            calls.add(names -> dao.findFirst(names, cond, biRowMapper));
            calls.add(names -> dao.findOnlyOne(names, cond));
            calls.add(names -> dao.findOnlyOne(names, cond, rowMapper));
            calls.add(names -> dao.query(names, cond));
            calls.add(names -> dao.list(names, cond));
            calls.add(names -> dao.list(names, cond, rowMapper));
            calls.add(names -> dao.list(names, cond, biRowMapper));
            calls.add(names -> dao.stream(names, cond).count());
            calls.add(names -> dao.stream(names, cond, rowMapper).count());
            // Only the first page is read: the no-op parameter setter would fetch it again forever.
            calls.add(names -> dao.paginate(names, ordered, 10, (q, page) -> {
            }).first());
            calls.add(names -> dao.forEach(names, cond, (Jdbc.RowConsumer) rs -> {
            }));
            calls.add(names -> dao.foreach(names, cond, rowConsumer));
            return calls;
        }

        private List<SelectCall> prepareCalls(final DaoBase<SelectRow, ?> dao) {
            final Condition cond = Filters.eq("id", 1L);
            final List<SelectCall> calls = new ArrayList<>();

            calls.add(names -> dao.prepareQuery(names, cond).close());
            calls.add(names -> dao.prepareQueryForLargeResult(names, cond).close());
            calls.add(names -> dao.prepareNamedQuery(names, cond).close());
            calls.add(names -> dao.prepareNamedQueryForLargeResult(names, cond).close());
            return calls;
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nullEmptyOrBlankSelectPropNameIsRejectedWithIllegalArgumentException(final boolean unchecked) throws Exception {
            final ReadOps<SelectRow, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedSelectRowDao.class, ds) : JdbcUtil.createDao(SelectRowDao.class, ds);
            final List<SelectCall> calls = readCalls(dao);

            for (int i = 0; i < calls.size(); i++) {
                final SelectCall call = calls.get(i);

                for (final Collection<String> names : List.of(Arrays.asList("id", null), List.of("id", ""), List.of("id", "  "))) {
                    assertThrows(IllegalArgumentException.class, () -> call.run(names), "call #" + i + " with " + names);
                }

                // A valid selection runs.
                call.run(List.of("id", "name"));
            }

            assertEquals(1L, dao.findFirst(List.of("id"), Filters.eq("id", 1L)).get().getId());
        }

        // The DaoBase/UncheckedDaoBase prepare*(selectPropNames, cond) builders validate the names as the ReadOps reads do, and
        // select all properties for a null or empty selection, as their javadoc states.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void prepareWithNullEmptyOrBlankSelectPropNameIsRejectedWithIllegalArgumentException(final boolean unchecked) throws Exception {
            final DaoBase<SelectRow, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedSelectRowDao.class, ds) : JdbcUtil.createDao(SelectRowDao.class, ds);
            final List<SelectCall> calls = prepareCalls(dao);

            for (int i = 0; i < calls.size(); i++) {
                final SelectCall call = calls.get(i);

                for (final Collection<String> names : List.of(Arrays.asList("id", null), List.of("id", ""), List.of("id", "  "))) {
                    assertThrows(IllegalArgumentException.class, () -> call.run(names), "call #" + i + " with " + names);
                }

                assertThrows(IllegalArgumentException.class, () -> call.run(Arrays.asList((String) null)), "call #" + i);

                // A valid, a null and an empty selection run.
                call.run(List.of("id", "name"));
                call.run(null);
                call.run(List.of());
            }

            try (PreparedQuery query = dao.prepareQuery(List.of(), Filters.eq("id", 2L))) {
                final SelectRow row = query.findOnlyOne(SelectRow.class).get();
                assertEquals(2L, row.getId());
                assertEquals("b", row.getName());
            }
        }
    }

    // ==================== Checked / Unchecked Twin Contract ====================

    /**
     * Every read of {@link ReadOps} and every SELECT builder of {@link DaoBase} gives the same outcome on a checked and
     * on an unchecked DAO: equal results and the same argument failures. Where the checked DAO throws
     * {@code SQLException}, the unchecked DAO throws {@code UncheckedSQLException} with that SQL state, never a checked
     * exception or an {@code UndeclaredThrowableException}.
     */
    @Nested
    class CheckedUncheckedTwinTests {
        private JdbcDataSource ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:read_ops_twin_" + UUID.randomUUID());
            keeper = ds.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE select_row(id BIGINT PRIMARY KEY, name VARCHAR)");
                stmt.execute("INSERT INTO select_row VALUES(1,'a'),(2,'b'),(3,NULL)");
            }
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        // The first selected name is also the single property of the queryFor*, list and stream overloads that take one.
        private static String property(final Collection<String> names) {
            return names == null ? "id" : names.iterator().next();
        }

        private static <T> List<T> drain(final Stream<T> stream) {
            try (stream) {
                return stream.toList();
            }
        }

        // Only the first page is read: the no-op parameter setter would fetch it again forever.
        private static <T> Object firstPage(final Stream<T> pages) {
            try (pages) {
                return pages.first();
            }
        }

        private Map<String, TwinCall> calls() {
            // On the "name" column these callbacks fail with a data conversion SQLException while a row is read.
            final Jdbc.RowMapper<String> mapper = rs -> "#" + rs.getLong(1);
            final Jdbc.BiRowMapper<String> biMapper = (rs, labels) -> labels.get(0) + "=" + rs.getLong(1);
            final Jdbc.RowFilter filter = rs -> rs.getLong(1) != 2;
            final Jdbc.BiRowFilter biFilter = (rs, labels) -> rs.getLong(1) != 2;
            final Jdbc.ResultExtractor<List<String>> extractor = Jdbc.ResultExtractor.toList(mapper);
            final Jdbc.BiResultExtractor<List<String>> biExtractor = (rs, labels) -> rs.next() ? List.of(labels.get(0) + "=" + rs.getLong(1)) : List.of();
            final Jdbc.BiParametersSetter<PreparedQuery, Object> setter = (q, previous) -> {
            };
            final Map<String, TwinCall> calls = new LinkedHashMap<>();

            calls.put("exists", (d, n, c) -> d.exists(c));
            calls.put("notExists", (d, n, c) -> d.notExists(c));
            calls.put("count", (d, n, c) -> d.count(c));

            calls.put("findFirst(cond)", (d, n, c) -> d.findFirst(c));
            calls.put("findFirst(cond, mapper)", (d, n, c) -> d.findFirst(c, mapper));
            calls.put("findFirst(cond, biMapper)", (d, n, c) -> d.findFirst(c, biMapper));
            calls.put("findFirst(names, cond)", (d, n, c) -> d.findFirst(n, c));
            calls.put("findFirst(names, cond, mapper)", (d, n, c) -> d.findFirst(n, c, mapper));
            calls.put("findFirst(names, cond, biMapper)", (d, n, c) -> d.findFirst(n, c, biMapper));
            calls.put("findOnlyOne(cond)", (d, n, c) -> d.findOnlyOne(c));
            calls.put("findOnlyOne(cond, mapper)", (d, n, c) -> d.findOnlyOne(c, mapper));
            calls.put("findOnlyOne(cond, biMapper)", (d, n, c) -> d.findOnlyOne(c, biMapper));
            calls.put("findOnlyOne(names, cond)", (d, n, c) -> d.findOnlyOne(n, c));
            calls.put("findOnlyOne(names, cond, mapper)", (d, n, c) -> d.findOnlyOne(n, c, mapper));
            calls.put("findOnlyOne(names, cond, biMapper)", (d, n, c) -> d.findOnlyOne(n, c, biMapper));

            calls.put("queryForBoolean", (d, n, c) -> d.queryForBoolean(property(n), c));
            calls.put("queryForChar", (d, n, c) -> d.queryForChar(property(n), c));
            calls.put("queryForByte", (d, n, c) -> d.queryForByte(property(n), c));
            calls.put("queryForShort", (d, n, c) -> d.queryForShort(property(n), c));
            calls.put("queryForInt", (d, n, c) -> d.queryForInt(property(n), c));
            calls.put("queryForLong", (d, n, c) -> d.queryForLong(property(n), c));
            calls.put("queryForFloat", (d, n, c) -> d.queryForFloat(property(n), c));
            calls.put("queryForDouble", (d, n, c) -> d.queryForDouble(property(n), c));
            calls.put("queryForString", (d, n, c) -> d.queryForString(property(n), c));
            calls.put("queryForDate", (d, n, c) -> d.queryForDate(property(n), c));
            calls.put("queryForTime", (d, n, c) -> d.queryForTime(property(n), c));
            calls.put("queryForTimestamp", (d, n, c) -> d.queryForTimestamp(property(n), c));
            calls.put("queryForBytes", (d, n, c) -> {
                final Nullable<byte[]> bytes = d.queryForBytes(property(n), c);
                return bytes.isPresent() ? Arrays.toString(bytes.get()) : "empty";
            });
            calls.put("queryForSingleValue", (d, n, c) -> d.queryForSingleValue(property(n), c, Long.class));
            calls.put("queryForSingleNonNull(type)", (d, n, c) -> d.queryForSingleNonNull(property(n), c, Long.class));
            calls.put("queryForSingleNonNull(mapper)", (d, n, c) -> d.queryForSingleNonNull(property(n), c, mapper));
            calls.put("queryForUniqueValue", (d, n, c) -> d.queryForUniqueValue(property(n), c, Long.class));
            calls.put("queryForUniqueNonNull(type)", (d, n, c) -> d.queryForUniqueNonNull(property(n), c, Long.class));
            calls.put("queryForUniqueNonNull(mapper)", (d, n, c) -> d.queryForUniqueNonNull(property(n), c, mapper));

            calls.put("query(cond)", (d, n, c) -> d.query(c));
            calls.put("query(names, cond)", (d, n, c) -> d.query(n, c));
            calls.put("query(cond, extractor)", (d, n, c) -> d.query(c, extractor));
            calls.put("query(names, cond, extractor)", (d, n, c) -> d.query(n, c, extractor));
            calls.put("query(cond, biExtractor)", (d, n, c) -> d.query(c, biExtractor));
            calls.put("query(names, cond, biExtractor)", (d, n, c) -> d.query(n, c, biExtractor));

            calls.put("list(cond)", (d, n, c) -> d.list(c));
            calls.put("list(cond, mapper)", (d, n, c) -> d.list(c, mapper));
            calls.put("list(cond, biMapper)", (d, n, c) -> d.list(c, biMapper));
            calls.put("list(cond, filter, mapper)", (d, n, c) -> d.list(c, filter, mapper));
            calls.put("list(cond, biFilter, biMapper)", (d, n, c) -> d.list(c, biFilter, biMapper));
            calls.put("list(names, cond)", (d, n, c) -> d.list(n, c));
            calls.put("list(names, cond, mapper)", (d, n, c) -> d.list(n, c, mapper));
            calls.put("list(names, cond, biMapper)", (d, n, c) -> d.list(n, c, biMapper));
            calls.put("list(names, cond, filter, mapper)", (d, n, c) -> d.list(n, c, filter, mapper));
            calls.put("list(names, cond, biFilter, biMapper)", (d, n, c) -> d.list(n, c, biFilter, biMapper));
            calls.put("list(name, cond)", (d, n, c) -> d.list(property(n), c));
            calls.put("list(name, cond, mapper)", (d, n, c) -> d.list(property(n), c, mapper));
            calls.put("list(name, cond, filter, mapper)", (d, n, c) -> d.list(property(n), c, filter, mapper));

            calls.put("stream(cond)", (d, n, c) -> drain(d.stream(c)));
            calls.put("stream(cond, mapper)", (d, n, c) -> drain(d.stream(c, mapper)));
            calls.put("stream(cond, biMapper)", (d, n, c) -> drain(d.stream(c, biMapper)));
            calls.put("stream(cond, filter, mapper)", (d, n, c) -> drain(d.stream(c, filter, mapper)));
            calls.put("stream(cond, biFilter, biMapper)", (d, n, c) -> drain(d.stream(c, biFilter, biMapper)));
            calls.put("stream(names, cond)", (d, n, c) -> drain(d.stream(n, c)));
            calls.put("stream(names, cond, mapper)", (d, n, c) -> drain(d.stream(n, c, mapper)));
            calls.put("stream(names, cond, biMapper)", (d, n, c) -> drain(d.stream(n, c, biMapper)));
            calls.put("stream(names, cond, filter, mapper)", (d, n, c) -> drain(d.stream(n, c, filter, mapper)));
            calls.put("stream(names, cond, biFilter, biMapper)", (d, n, c) -> drain(d.stream(n, c, biFilter, biMapper)));
            calls.put("stream(name, cond)", (d, n, c) -> drain(d.stream(property(n), c)));
            calls.put("stream(name, cond, mapper)", (d, n, c) -> drain(d.stream(property(n), c, mapper)));
            calls.put("stream(name, cond, filter, mapper)", (d, n, c) -> drain(d.stream(property(n), c, filter, mapper)));

            calls.put("paginate(cond)", (d, n, c) -> firstPage(d.paginate(c, 10, setter)));
            calls.put("paginate(cond, extractor)", (d, n, c) -> firstPage(d.paginate(c, 10, setter, extractor)));
            calls.put("paginate(cond, biExtractor)", (d, n, c) -> firstPage(d.paginate(c, 10, setter, biExtractor)));
            calls.put("paginate(names, cond)", (d, n, c) -> firstPage(d.paginate(n, c, 10, setter)));
            calls.put("paginate(names, cond, extractor)", (d, n, c) -> firstPage(d.paginate(n, c, 10, setter, extractor)));
            calls.put("paginate(names, cond, biExtractor)", (d, n, c) -> firstPage(d.paginate(n, c, 10, setter, biExtractor)));

            calls.put("forEach(cond, consumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(c, (Jdbc.RowConsumer) rs -> seen.add(mapper.apply(rs)));
                return seen;
            });
            calls.put("forEach(cond, biConsumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(c, (Jdbc.BiRowConsumer) (rs, labels) -> seen.add(biMapper.apply(rs, labels)));
                return seen;
            });
            calls.put("forEach(cond, filter, consumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(c, filter, rs -> seen.add(mapper.apply(rs)));
                return seen;
            });
            calls.put("forEach(cond, biFilter, biConsumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(c, biFilter, (rs, labels) -> seen.add(biMapper.apply(rs, labels)));
                return seen;
            });
            calls.put("forEach(names, cond, consumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(n, c, (Jdbc.RowConsumer) rs -> seen.add(mapper.apply(rs)));
                return seen;
            });
            calls.put("forEach(names, cond, biConsumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(n, c, (Jdbc.BiRowConsumer) (rs, labels) -> seen.add(biMapper.apply(rs, labels)));
                return seen;
            });
            calls.put("forEach(names, cond, filter, consumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(n, c, filter, rs -> seen.add(mapper.apply(rs)));
                return seen;
            });
            calls.put("forEach(names, cond, biFilter, biConsumer)", (d, n, c) -> {
                final List<String> seen = new ArrayList<>();
                d.forEach(n, c, biFilter, (rs, labels) -> seen.add(biMapper.apply(rs, labels)));
                return seen;
            });
            calls.put("foreach(cond, rowConsumer)", (d, n, c) -> {
                final List<Object> seen = new ArrayList<>();
                d.foreach(c, row -> seen.addAll(row.toList()));
                return seen;
            });
            calls.put("foreach(names, cond, rowConsumer)", (d, n, c) -> {
                final List<Object> seen = new ArrayList<>();
                d.foreach(n, c, row -> seen.addAll(row.toList()));
                return seen;
            });

            calls.put("prepareQuery(cond)", (d, n, c) -> {
                try (var query = d.prepareQuery(c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareQuery(names, cond)", (d, n, c) -> {
                try (var query = d.prepareQuery(n, c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareQueryForLargeResult(cond)", (d, n, c) -> {
                try (var query = d.prepareQueryForLargeResult(c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareQueryForLargeResult(names, cond)", (d, n, c) -> {
                try (var query = d.prepareQueryForLargeResult(n, c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareNamedQuery(cond)", (d, n, c) -> {
                try (var query = d.prepareNamedQuery(c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareNamedQuery(names, cond)", (d, n, c) -> {
                try (var query = d.prepareNamedQuery(n, c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareNamedQueryForLargeResult(cond)", (d, n, c) -> {
                try (var query = d.prepareNamedQueryForLargeResult(c)) {
                    return query.list(SelectRow.class);
                }
            });
            calls.put("prepareNamedQueryForLargeResult(names, cond)", (d, n, c) -> {
                try (var query = d.prepareNamedQueryForLargeResult(n, c)) {
                    return query.list(SelectRow.class);
                }
            });

            return calls;
        }

        private static String describe(final Object value) {
            if (value instanceof final SelectRow row) {
                return "Row(" + row.getId() + "," + row.getName() + ")";
            } else if (value instanceof final com.landawn.abacus.util.u.Optional<?> optional) {
                return optional.isPresent() ? "Optional(" + describe(optional.get()) + ")" : "Optional.empty";
            } else if (value instanceof final Dataset dataset) {
                final StringBuilder sb = new StringBuilder("Dataset").append(dataset.columnNames());

                for (int i = 0, columns = dataset.columnNames().size(); i < dataset.size(); i++) {
                    for (int j = 0; j < columns; j++) {
                        sb.append('|').append((Object) dataset.get(i, j));
                    }
                }

                return sb.toString();
            } else if (value instanceof final Collection<?> elements) {
                return elements.stream().map(CheckedUncheckedTwinTests::describe).toList().toString();
            }

            return String.valueOf(value);
        }

        private static String outcome(final TwinCall call, final ReadOps<SelectRow, ?> dao, final Collection<String> names, final Condition cond) {
            try {
                return "value " + describe(call.run(dao, names, cond));
            } catch (final SQLException e) {
                return "SQLException " + e.getSQLState();
            } catch (final UncheckedSQLException e) {
                return "UncheckedSQLException " + (e.getCause() instanceof final SQLException sql ? sql.getSQLState() : e.getCause());
            } catch (final Exception e) {
                return e.getClass().getName();
            }
        }

        @Test
        void checkedAndUncheckedDaos_sameArguments_giveTheSameOutcome() {
            final ReadOps<SelectRow, ?> checked = JdbcUtil.createDao(SelectRowDao.class, ds);
            final ReadOps<SelectRow, ?> unchecked = JdbcUtil.createDao(UncheckedSelectRowDao.class, ds);
            // One row, a row holding NULL, no row, several rows (ordered, as paginate requires), a statement the database
            // rejects, and a missing condition.
            final List<Condition> conditions = Arrays.asList(Filters.eq("id", 1L), Filters.eq("id", 3L), Filters.eq("id", 9L),
                    Filters.expr("id > 0 ORDER BY id"), Filters.expr("no_such_column = 1 ORDER BY id"), null);
            final List<Collection<String>> selections = Arrays.asList(List.of("id", "name"), List.of("name"), List.of("no_such_column"), List.of(" "), null);
            final List<String> differences = new ArrayList<>();
            int sqlFailures = 0;

            for (final Map.Entry<String, TwinCall> entry : calls().entrySet()) {
                final boolean lazy = entry.getKey().startsWith("stream") || entry.getKey().startsWith("paginate");

                for (final Condition cond : conditions) {
                    for (final Collection<String> names : selections) {
                        final String expected = outcome(entry.getValue(), checked, names, cond);
                        final String actual = outcome(entry.getValue(), unchecked, names, cond);
                        final String where = entry.getKey() + " " + names + " " + cond + ": checked=" + expected + ", unchecked=" + actual;

                        if (expected.startsWith("SQLException ")) {
                            sqlFailures++;

                            // A stream reports SQL failures while it is read, where no checked exception can be thrown.
                            if (lazy || !actual.equals("Unchecked" + expected)) {
                                differences.add(where);
                            }
                        } else if (!actual.equals(expected) || (!lazy && expected.startsWith("UncheckedSQLException "))) {
                            differences.add(where);
                        }
                    }
                }
            }

            assertEquals(List.of(), differences);
            assertTrue(sqlFailures > 300, "SQL failures compared: " + sqlFailures);
        }
    }

    interface TwinCall {
        Object run(ReadOps<SelectRow, ?> dao, Collection<String> selectPropNames, Condition cond) throws Exception;
    }

    // ==================== Shared Test Fixtures ====================

    interface TestDao extends Dao<TestEntity, TestDao> {
    }

    static final class TestEntity {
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

    public static final class ReadOpsPerson {
        @Id
        private long id;
        private int age;
        private Integer score;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public int getAge() {
            return age;
        }

        public void setAge(final int age) {
            this.age = age;
        }

        public Integer getScore() {
            return score;
        }

        public void setScore(final Integer score) {
            this.score = score;
        }
    }

    interface PersonDao extends Dao<ReadOpsPerson, PersonDao> {
    }

    interface UncheckedPersonDao extends UncheckedDao<ReadOpsPerson, UncheckedPersonDao> {
    }

    @Table("spd_row")
    public static class SpdRow {
        @Id
        private long id;
        private String code;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public interface PlainDao extends CrudDao<SpdRow, Long, PlainDao> {
    }

    public interface UncheckedPlainDao extends UncheckedCrudDao<SpdRow, Long, UncheckedPlainDao> {
    }

    public interface OverridingDao extends CrudDao<SpdRow, Long, OverridingDao> {
        @SuppressWarnings("unchecked")
        @Override
        default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (List<R>) List.of("list-override:" + singleSelectPropName);
        }

        @SuppressWarnings("unchecked")
        @Override
        default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (Stream<R>) Stream.of("stream-override:" + singleSelectPropName);
        }
    }

    public interface UncheckedOverridingDao extends UncheckedCrudDao<SpdRow, Long, UncheckedOverridingDao> {
        @SuppressWarnings("unchecked")
        @Override
        default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (List<R>) List.of("list-override:" + singleSelectPropName);
        }

        @SuppressWarnings("unchecked")
        @Override
        default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (Stream<R>) Stream.of("stream-override:" + singleSelectPropName);
        }
    }

    @Table("select_row")
    public static class SelectRow {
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

    public interface SelectRowDao extends CrudDao<SelectRow, Long, SelectRowDao> {
    }

    public interface UncheckedSelectRowDao extends UncheckedCrudDao<SelectRow, Long, UncheckedSelectRowDao> {
    }

    interface SelectCall {
        void run(Collection<String> selectPropNames) throws Exception;
    }

    interface StringDao extends Dao<String, StringDao> {
    }
}
