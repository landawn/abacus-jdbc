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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;

/**
 * Regression tests for the default methods re-declared by {@link UncheckedReadOps}, mirroring {@link ReadOpsTest}
 * so the unchecked twin keeps the same validation and delegation behaviour as {@link ReadOps}.
 */
public class UncheckedReadOpsTest extends TestBase {

    interface TestUncheckedDao extends UncheckedDao<TestEntity, TestUncheckedDao> {
    }

    interface UncheckedStringDao extends UncheckedDao<String, UncheckedStringDao> {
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

    private static TestUncheckedDao newDao() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        return dao;
    }

    @Test
    public void testCount_DeclaresArithmeticException() throws NoSuchMethodException {
        assertTrue(Arrays.asList(UncheckedReadOps.class.getDeclaredMethod("count", Condition.class).getExceptionTypes()).contains(ArithmeticException.class),
                "UncheckedReadOps.count(Condition) must declare ArithmeticException");
    }

    @Test
    public void testNotExists_NegatesExists() {
        final TestUncheckedDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        when(dao.exists(cond)).thenReturn(true, false);

        assertFalse(dao.notExists(cond));
        assertTrue(dao.notExists(cond));
    }

    @Test
    public void testList_SingleProp_ForwardsSingletonSelectListAndTypedMapper() throws SQLException {
        final TestUncheckedDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> expected = List.of("alice");
        Mockito.doReturn(expected).when(dao).list(anyList(), same(cond), ArgumentMatchers.<Jdbc.RowMapper<?>> any());

        assertSame(expected, dao.list("name", cond));

        @SuppressWarnings({ "unchecked", "rawtypes" })
        final ArgumentCaptor<Jdbc.RowMapper<?>> mapperCaptor = ArgumentCaptor.forClass((Class) Jdbc.RowMapper.class);
        verify(dao).list(eq(List.of("name")), same(cond), mapperCaptor.capture());

        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("alice");
        when(rs.getObject(1)).thenReturn("alice");
        assertEquals("alice", mapperCaptor.getValue().apply(rs));
    }

    @Test
    public void testList_SingleProp_ValidatesBeforeDelegating() {
        final TestUncheckedDao dao = newDao();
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
    public void testList_SinglePropWithFilterAndMapper_ForwardsSingletonSelectList() {
        final TestUncheckedDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final Jdbc.RowFilter rowFilter = rs -> true;
        final List<String> expected = List.of("x");

        Mockito.doReturn(expected).when(dao).list(eq(List.of("name")), same(cond), same(rowFilter), same(rowMapper));

        assertSame(expected, dao.list("name", cond, rowFilter, rowMapper));
    }

    @Test
    public void testForeach_ValidatesBeforeDelegating() {
        final TestUncheckedDao dao = newDao();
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
    public void testForeach_NullSelectPropNames_IsForwardedAsSelectAll() {
        final TestUncheckedDao dao = newDao();
        final Condition cond = Mockito.mock(Condition.class);
        final Consumer<DisposableObjArray> consumer = row -> {
        };
        Mockito.doNothing().when(dao).forEach(ArgumentMatchers.<List<String>> isNull(), same(cond), any(Jdbc.RowConsumer.class));

        dao.foreach(null, cond, consumer);

        verify(dao).forEach(ArgumentMatchers.<List<String>> isNull(), same(cond), any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testForeach_NullTargetEntityClassFallsBackCleanly() {
        final TestUncheckedDao uncheckedDao = mock(TestUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(uncheckedDao).targetEntityClass();

        final Condition cond = Filters.eq("id", 1L);
        uncheckedDao.foreach(cond, row -> {
        });
        uncheckedDao.foreach(List.of("name"), cond, row -> {
        });
        verify(uncheckedDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
        verify(uncheckedDao).forEach(eq(List.of("name")), eq(cond), any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testForeachAgainstResultSetForNonBeanTargetEntityClass() throws SQLException {
        final UncheckedStringDao uncheckedStringDao = mock(UncheckedStringDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(uncheckedStringDao).targetEntityClass();

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:unchecked_non_bean_foreach_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 'hello' AS val")) {
            final Condition cond = Filters.alwaysTrue();
            final List<Object> uncheckedCaptured = new ArrayList<>();
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(uncheckedStringDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(2);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(uncheckedStringDao).forEach(eq(List.of("val")), eq(cond), any(Jdbc.RowConsumer.class));

            uncheckedStringDao.foreach(cond, row -> uncheckedCaptured.add(row.get(0)));
            uncheckedStringDao.foreach(List.of("val"), cond, row -> uncheckedCaptured.add(row.get(0)));
            assertEquals(List.of("hello", "hello"), uncheckedCaptured);
        }
    }
}
