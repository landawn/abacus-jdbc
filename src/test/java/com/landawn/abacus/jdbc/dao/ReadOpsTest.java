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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.OptionalInt;

/**
 * Regression tests for the default methods of {@link ReadOps}: argument validation happens before any
 * delegation, and the single-property {@code list}/{@code stream} overloads forward exactly a singleton
 * select list plus a row mapper typed by the entity property.
 */
public class ReadOpsTest extends TestBase {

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

    private static TestDao newDao() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        return dao;
    }

    @Test
    public void testNotExists_NegatesExists() throws SQLException {
        final TestDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        when(dao.exists(cond)).thenReturn(true, false);

        assertFalse(dao.notExists(cond));
        assertTrue(dao.notExists(cond));
    }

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

    private static JdbcDataSource people() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:read_ops_types_" + System.nanoTime());
        return ds;
    }

    private static void insertPerson(final JdbcDataSource ds) throws SQLException {
        JdbcUtil.executeUpdate(ds, "CREATE TABLE read_ops_person (id BIGINT PRIMARY KEY, age INT, score INT)");
        JdbcUtil.executeUpdate(ds, "INSERT INTO read_ops_person (id, age, score) VALUES (1, NULL, NULL)");
    }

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
}
