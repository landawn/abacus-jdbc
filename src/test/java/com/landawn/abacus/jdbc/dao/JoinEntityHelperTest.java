package com.landawn.abacus.jdbc.dao;

import static com.landawn.abacus.query.Dsl.PLC;
import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.JsonXmlCreator;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.u.Optional;

import lombok.Data;

public class JoinEntityHelperTest extends TestBase {

    interface TestJoinDao extends Dao<TestEntity, TestJoinDao>, JoinEntityHelper<TestEntity, TestJoinDao> {
    }

    static final class TestEntity {
        private int id;
        private Object orders;
        private Object addresses;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public Object getOrders() {
            return orders;
        }

        public void setOrders(final Object orders) {
            this.orders = orders;
        }

        public Object getAddresses() {
            return addresses;
        }

        public void setAddresses(final Object addresses) {
            this.addresses = addresses;
        }
    }

    @Test
    public void testFindFirst_LoadsRequestedJoinEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        Optional<TestEntity> result = dao.findFirst(null, String.class, condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).findFirst(null, condition);
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testFindFirst_LoadsAllJoinEntitiesWhenRequested() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst((Collection<String>) null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadAllJoinEntities(entity);

        Optional<TestEntity> result = dao.findFirst(null, true, condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testFindOnlyOne_LoadsEachRequestedJoinEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(Integer.class));

        Optional<TestEntity> result = dao.findOnlyOne(null, List.of(String.class, Integer.class), condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadJoinEntities(entity, String.class);
        verify(dao).loadJoinEntities(entity, Integer.class);
    }

    // findFirst(selectPropNames, Collection<Class<?>>, cond) - loops over each class
    @Test
    public void testFindFirst_LoadsEachRequestedJoinEntity_CollectionOfClasses() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(Integer.class));

        Optional<TestEntity> result = dao.findFirst(null, List.of(String.class, Integer.class), condition);

        assertTrue(result.isPresent());
        verify(dao).loadJoinEntities(entity, String.class);
        verify(dao).loadJoinEntities(entity, Integer.class);
    }

    // findOnlyOne(selectPropNames, Class<?>, cond) - single class overload
    @Test
    public void testFindOnlyOne_LoadsSingleJoinEntityClass() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class));

        Optional<TestEntity> result = dao.findOnlyOne(null, String.class, condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadJoinEntities(entity, String.class);
    }

    // findOnlyOne(selectPropNames, boolean includeAll, cond) - boolean overload
    @Test
    public void testFindOnlyOne_LoadsAllJoinEntitiesWhenRequested() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne((Collection<String>) null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadAllJoinEntities(entity);

        Optional<TestEntity> result = dao.findOnlyOne(null, true, condition);

        assertTrue(result.isPresent());
        verify(dao).loadAllJoinEntities(entity);
    }

    // list(selectPropNames, Class<?>, cond)
    @Test
    public void testList_LoadsSingleJoinEntityClass() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);
        doNothing().when(dao).loadJoinEntities(eq(entities), eq(String.class));

        List<TestEntity> result = dao.list(null, String.class, condition);

        assertNotNull(result);
        assertEquals(1, result.size());
        verify(dao).loadJoinEntities(entities, String.class);
    }

    // list(selectPropNames, Collection<Class<?>>, cond)
    @Test
    public void testList_LoadsCollectionOfJoinEntityClasses() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);
        doNothing().when(dao).loadJoinEntities(eq(entities), eq(String.class));
        doNothing().when(dao).loadJoinEntities(eq(entities), eq(Integer.class));

        List<TestEntity> result = dao.list(null, List.of(String.class, Integer.class), condition);

        assertNotNull(result);
        verify(dao).loadJoinEntities(entities, String.class);
        verify(dao).loadJoinEntities(entities, Integer.class);
    }

    // list(selectPropNames, boolean, cond)
    @Test
    public void testList_LoadsAllJoinEntitiesWhenRequested() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);
        doNothing().when(dao).loadAllJoinEntities(entities);

        List<TestEntity> result = dao.list(null, true, condition);

        assertNotNull(result);
        verify(dao).loadAllJoinEntities(entities);
    }

    // loadJoinEntities(entity, Class<?>) delegates to loadJoinEntities(entity, class, null)
    @Test
    public void testLoadJoinEntities_SingleEntity_ClassOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class), isNull());

        dao.loadJoinEntities(entity, String.class);

        verify(dao).loadJoinEntities(entity, String.class, null);
    }

    // loadJoinEntities(entities, Class<?>) delegates to loadJoinEntities(entities, class, null)
    @Test
    public void testLoadJoinEntities_CollectionEntity_ClassOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntities(eq(entities), eq(String.class), isNull());

        dao.loadJoinEntities(entities, String.class);

        verify(dao).loadJoinEntities(entities, String.class, null);
    }

    // loadJoinEntities(entity, String) delegates to loadJoinEntities(entity, String, null)
    @Test
    public void testLoadJoinEntities_SingleEntity_PropNameOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntities(eq(entity), eq("orders"), isNull());

        dao.loadJoinEntities(entity, "orders");

        verify(dao).loadJoinEntities(entity, "orders", null);
    }

    // loadJoinEntitiesIfAbsent(entity, Class<?>) delegates to loadJoinEntitiesIfAbsent(entity, class, null)
    @Test
    public void testloadJoinEntitiesIfAbsent_SingleEntity_ClassOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), eq(String.class), isNull());

        dao.loadJoinEntitiesIfAbsent(entity, String.class);

        verify(dao).loadJoinEntitiesIfAbsent(entity, String.class, null);
    }

    // loadJoinEntitiesIfAbsent(entities, Class<?>) delegates to loadJoinEntitiesIfAbsent(entities, class, null)
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_ClassOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entities), eq(String.class), isNull());

        dao.loadJoinEntitiesIfAbsent(entities, String.class);

        verify(dao).loadJoinEntitiesIfAbsent(entities, String.class, null);
    }

    // loadJoinEntities(entity, Collection<String> joinEntityPropNames) — loops over each name (lines 745-753).
    @Test
    public void testLoadJoinEntities_Entity_PropNames_LoopsEach() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString(), isNull());
            Mockito.doCallRealMethod().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders", "addresses"));

            verify(dao).loadJoinEntities(entity, "orders");
            verify(dao).loadJoinEntities(entity, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_EmptyShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        // Empty propNames should not invoke per-name overload at all.
        dao.loadJoinEntities(entity, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    // loadJoinEntities(entity, propNames, inParallel=false) — falls through to non-parallel path.
    @Test
    public void testLoadJoinEntities_Entity_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        dao.loadJoinEntities(entity, List.of("orders"), false);

        verify(dao).loadJoinEntities(entity, List.of("orders"));
    }

    // loadJoinEntities(entity, propNames, executor) — uses executor and completes futures.
    @Test
    public void testLoadJoinEntities_Entity_PropNames_WithExecutor_RunsLoad() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entity, "orders");
            verify(dao).loadJoinEntities(entity, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_WithExecutor_EmptyShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntities(entity, List.<String> of(), Runnable::run);
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyString());
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            when(dao.executor()).thenReturn(Runnable::run);
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders"), true);

            verify(dao).executor();
        }
    }

    // loadJoinEntities(entities, Collection<String> joinEntityPropNames) — loops over each name.
    @Test
    public void testLoadJoinEntities_Entities_PropNames_LoopsEach() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders", "addresses"));

            verify(dao).loadJoinEntities(entities, "orders");
            verify(dao).loadJoinEntities(entities, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_EmptyEntitiesShortCircuits() throws SQLException {
        // The names are checked also with no entities; this mocked DAO has no join metadata, so the check is stubbed out.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

            dao.loadJoinEntities(List.<TestEntity> of(), List.of("orders"));
            Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyCollection());

        dao.loadJoinEntities(entities, List.of("orders"), false);

        verify(dao).loadJoinEntities(entities, List.of("orders"));
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_WithExecutor_RunsLoad() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entities, "orders");
            verify(dao).loadJoinEntities(entities, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_WithExecutor_EmptyShortCircuits() throws SQLException {
        // The names are checked also with no entities; this mocked DAO has no join metadata, so the check is stubbed out.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

            dao.loadJoinEntities(List.<TestEntity> of(), List.of("orders"), Runnable::run);
            Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            when(dao.executor()).thenReturn(Runnable::run);
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders"), true);

            verify(dao).executor();
        }
    }

    // loadAllJoinEntities(entity, boolean) — both true/false branches.
    @Test
    public void testLoadAllJoinEntities_Entity_InParallelFalse_DelegatesToSerial() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadAllJoinEntities(entity);

        dao.loadAllJoinEntities(entity, false);

        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testLoadAllJoinEntities_Entity_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntities(entity, true);

        verify(dao).executor();
    }

    @Test
    public void testLoadAllJoinEntities_Entities_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadAllJoinEntities(entities);

        dao.loadAllJoinEntities(entities, false);

        verify(dao).loadAllJoinEntities(entities);
    }

    @Test
    public void testLoadAllJoinEntities_Entities_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntities(entities, true);

        verify(dao).executor();
    }

    // loadJoinEntitiesIfAbsent variants.
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_LoopsEach() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "addresses"));

            verify(dao).loadJoinEntitiesIfAbsent(entity, "orders");
            verify(dao).loadJoinEntitiesIfAbsent(entity, "addresses");
        }
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_RechecksBeforeLoading() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            // Outside a transaction on the DAO's data source, the tasks go to the executor (inside one they run on the calling
            // thread, in it).
            Mockito.doReturn(Mockito.mock(javax.sql.DataSource.class)).when(dao).dataSource();
            TestEntity entity = new TestEntity();
            java.util.concurrent.Executor executor = command -> {
                entity.setOrders("already-loaded");
                command.run();
            };

            Mockito.doAnswer(invocation -> {
                entity.setOrders("loaded-by-dao");
                return null;
            }).when(dao).loadJoinEntities(entity, "orders");

            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders"), executor);

            assertEquals("already-loaded", entity.getOrders());
            verify(dao, Mockito.never()).loadJoinEntities(entity, "orders");
        }
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_InvalidNameRejectedBeforeAnyTaskSubmitted() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            List<Runnable> submitted = new ArrayList<>();
            Executor executor = submitted::add;

            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "noSuchProp"), executor));
            assertTrue(submitted.isEmpty(), "no load task may be left running after the invalid name is rejected");

            List<String> withNull = new ArrayList<>();
            withNull.add("orders");
            withNull.add(null);

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entity, withNull, executor));
            assertTrue(e.getMessage().contains("joinEntityPropName"), e.getMessage());
            assertTrue(submitted.isEmpty(), "no load task may be left running after the null name is rejected");
            verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.any(TestEntity.class), ArgumentMatchers.anyString());
        }
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_EmptyNameRejectedAndLoadedPropSkipped() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            // Outside a transaction on the DAO's data source, the tasks go to the executor (inside one they run on the calling
            // thread, in it).
            Mockito.doReturn(Mockito.mock(javax.sql.DataSource.class)).when(dao).dataSource();
            TestEntity entity = new TestEntity();
            entity.setAddresses("already-loaded");
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString(), isNull());
            List<Runnable> submitted = new ArrayList<>();
            Executor executor = command -> {
                submitted.add(command);
                command.run();
            };

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", ""), executor));
            assertTrue(e.getMessage().contains("joinEntityPropName"), e.getMessage());
            assertTrue(submitted.isEmpty());
            verify(dao, Mockito.never()).loadJoinEntities(eq(entity), ArgumentMatchers.anyString(), isNull());

            // Valid names: only the property that is still null gets a task.
            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "addresses"), executor);
            assertEquals(1, submitted.size());
            verify(dao).loadJoinEntities(entity, "orders", null);
            verify(dao, Mockito.never()).loadJoinEntities(entity, "addresses", null);
        }
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_LoopsEach() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntitiesIfAbsent(entities, List.of("orders", "addresses"));

            verify(dao).loadJoinEntitiesIfAbsent(entities, "orders");
            verify(dao).loadJoinEntitiesIfAbsent(entities, "addresses");
        }
    }

    // stream variants load joins while flattening split batches.
    @Test
    public void testStream_LoadsSingleJoinEntityClass() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity first = new TestEntity();
        TestEntity second = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        Collection<String> selectPropNames = null;

        when(dao.stream(selectPropNames, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(first, second));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));

        List<TestEntity> result = dao.stream(selectPropNames, String.class, condition).toList();

        assertEquals(2, result.size());
        verify(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
    }

    @Test
    public void testStream_LoadsCollectionOfJoinEntityClasses() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));

        List<TestEntity> result = dao.stream(null, List.of(String.class, Integer.class), condition).toList();

        assertEquals(1, result.size());
        verify(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
    }

    @Test
    public void testStream_EmptyJoinEntityClasses_ReturnsBaseStream() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity),
                com.landawn.abacus.util.stream.Stream.of(entity));

        assertEquals(List.of(entity), dao.stream(null, (Collection<Class<?>>) null, condition).toList());
        assertEquals(List.of(entity), dao.stream(null, List.of(), condition).toList());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.any(Class.class));
    }

    @Test
    public void testStream_LoadsAllJoinEntitiesWhenRequested() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        List<TestEntity> result = dao.stream(null, true, condition).toList();

        assertEquals(1, result.size());
        verify(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());
    }

    @Test
    public void testStream_IncludeAllJoinEntitiesFalse() {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));

        List<TestEntity> result = dao.stream(null, false, condition).toList();

        assertEquals(1, result.size());
    }

    // delegation: loadJoinEntities(entities, String) -> loadJoinEntities(entities, String, null)
    @Test
    public void testLoadJoinEntities_CollectionEntity_PropNameOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntities(eq(entities), eq("items"), isNull());

        dao.loadJoinEntities(entities, "items");

        verify(dao).loadJoinEntities(entities, "items", null);
    }

    // delegation: loadJoinEntitiesIfAbsent(entity, String) -> loadJoinEntitiesIfAbsent(entity, String, null)
    @Test
    public void testloadJoinEntitiesIfAbsent_SingleEntity_PropNameOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), eq("orders"), isNull());

        dao.loadJoinEntitiesIfAbsent(entity, "orders");

        verify(dao).loadJoinEntitiesIfAbsent(entity, "orders", null);
    }

    // delegation: loadJoinEntitiesIfAbsent(entities, String) -> loadJoinEntitiesIfAbsent(entities, String, null)
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_PropNameOnly_DelegatesTo3Param() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entities), eq("orders"), isNull());

        dao.loadJoinEntitiesIfAbsent(entities, "orders");

        verify(dao).loadJoinEntitiesIfAbsent(entities, "orders", null);
    }

    // edge: findFirst(selectPropNames, Class<?>, cond) - result not present
    @Test
    public void testFindFirst_Class_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findFirst(null, String.class, condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findFirst(selectPropNames, Collection<Class<?>>, cond) - result not present
    @Test
    public void testFindFirst_CollectionOfClasses_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findFirst(null, List.of(String.class, Integer.class), condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findFirst(selectPropNames, Collection<Class<?>>, cond) - joinEntitiesToLoad empty
    @Test
    public void testFindFirst_CollectionOfClasses_JoinEntitiesEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.of(entity));

        Optional<TestEntity> result = dao.findFirst(null, List.<Class<?>> of(), condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findFirst(selectPropNames, boolean, cond) - includeAllJoinEntities=false
    @Test
    public void testFindFirst_IncludeAllFalse_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.of(entity));

        Optional<TestEntity> result = dao.findFirst(null, false, condition);

        assertTrue(result.isPresent());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<TestEntity> any());
    }

    // edge: findFirst(selectPropNames, boolean, cond) - result not present when includeAll=true
    @Test
    public void testFindFirst_IncludeAll_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findFirst(null, true, condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<TestEntity> any());
    }

    // edge: findOnlyOne(selectPropNames, Class<?>, cond) - result not present
    @Test
    public void testFindOnlyOne_Class_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findOnlyOne(null, String.class, condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findOnlyOne(selectPropNames, Collection<Class<?>>, cond) - result not present
    @Test
    public void testFindOnlyOne_CollectionOfClasses_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findOnlyOne(null, List.of(String.class, Integer.class), condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findOnlyOne(selectPropNames, Collection<Class<?>>, cond) - joinEntitiesToLoad empty
    @Test
    public void testFindOnlyOne_CollectionOfClasses_JoinEntitiesEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.of(entity));

        Optional<TestEntity> result = dao.findOnlyOne(null, List.<Class<?>> of(), condition);

        assertTrue(result.isPresent());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: findOnlyOne(selectPropNames, boolean, cond) - includeAll=false
    @Test
    public void testFindOnlyOne_IncludeAllFalse_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.of(entity));

        Optional<TestEntity> result = dao.findOnlyOne(null, false, condition);

        assertTrue(result.isPresent());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<TestEntity> any());
    }

    // edge: findOnlyOne(selectPropNames, boolean, cond) - result not present when includeAll=true
    @Test
    public void testFindOnlyOne_IncludeAll_ResultNotPresent_ReturnsEmpty() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.empty());

        Optional<TestEntity> result = dao.findOnlyOne(null, true, condition);

        assertEquals(false, result.isPresent());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<TestEntity> any());
    }

    // edge: list(selectPropNames, Class<?>, cond) - result empty
    @Test
    public void testList_Class_ResultEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.list((Collection<String>) null, condition)).thenReturn(List.of());

        List<TestEntity> result = dao.list(null, String.class, condition);

        assertEquals(0, result.size());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: list(selectPropNames, Collection<Class<?>>, cond) - result empty
    @Test
    public void testList_CollectionOfClasses_ResultEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.list((Collection<String>) null, condition)).thenReturn(List.of());

        List<TestEntity> result = dao.list(null, List.of(String.class, Integer.class), condition);

        assertEquals(0, result.size());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: list(selectPropNames, Collection<Class<?>>, cond) - joinEntitiesToLoad empty
    @Test
    public void testList_CollectionOfClasses_JoinEntitiesEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);

        List<TestEntity> result = dao.list(null, List.<Class<?>> of(), condition);

        assertEquals(1, result.size());
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());
    }

    // edge: list(selectPropNames, boolean, cond) - includeAll=false
    @Test
    public void testList_IncludeAllFalse_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);

        List<TestEntity> result = dao.list(null, false, condition);

        assertEquals(1, result.size());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());
    }

    // edge: list(selectPropNames, boolean, cond) - result empty when includeAll=true
    @Test
    public void testList_IncludeAll_ResultEmpty_NoLoad() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.list((Collection<String>) null, condition)).thenReturn(List.of());

        List<TestEntity> result = dao.list(null, true, condition);

        assertEquals(0, result.size());
        verify(dao, Mockito.never()).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());
    }

    // edge: loadJoinEntities(entities, Collection<String>) - empty entities
    @Test
    public void testLoadJoinEntities_Entities_PropNames_EmptyPropNames_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        dao.loadJoinEntities(entities, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // edge: loadJoinEntities(entities, Collection<String>) - both empty
    @Test
    public void testLoadJoinEntities_Entities_PropNames_BothEmpty_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntities(List.<TestEntity> of(), List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // edge: loadJoinEntitiesIfAbsent(entity, Collection<String>) - empty propNames
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_EmptyPropNames_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntitiesIfAbsent(entity, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    // edge: loadJoinEntitiesIfAbsent(entities, Collection<String>) - empty propNames only
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_EmptyPropNames_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        dao.loadJoinEntitiesIfAbsent(entities, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // edge: loadJoinEntitiesIfAbsent(entities, Collection<String>) - both empty
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_BothEmpty_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // loadAllJoinEntities(entity) - calls loadJoinEntities with all join info keys
    @Test
    public void testLoadAllJoinEntities_SingleEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntities(entity);
        // verify delegation happened (keySet will be empty for TestEntity with no @JoinedBy)
        verify(dao).targetDaoInterface();
    }

    // loadAllJoinEntities(entities) - non-empty entities
    @Test
    public void testLoadAllJoinEntities_CollectionEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntities(entities);
        verify(dao).targetDaoInterface();
    }

    // edge: loadAllJoinEntities(entities) - empty entities early return
    @Test
    public void testLoadAllJoinEntities_CollectionEntity_EmptyEntities_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntities(List.<TestEntity> of());
        // should NOT call targetDaoInterface() or loadJoinEntities
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // loadAllJoinEntities(entity, Executor)
    @Test
    public void testLoadAllJoinEntities_SingleEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntities(entity, Runnable::run);
        verify(dao).targetDaoInterface();
    }

    // loadAllJoinEntities(entities, Executor) - non-empty
    @Test
    public void testLoadAllJoinEntities_CollectionEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntities(entities, Runnable::run);
        verify(dao).targetDaoInterface();
    }

    // edge: loadAllJoinEntities(entities, Executor) - empty entities
    @Test
    public void testLoadAllJoinEntities_CollectionEntity_WithExecutor_EmptyEntities_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntities(List.<TestEntity> of(), Runnable::run);
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // loadJoinEntitiesIfAbsent(entity, Collection<String>, boolean) - false branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        dao.loadJoinEntitiesIfAbsent(entity, List.of("orders"), false);

        verify(dao).loadJoinEntitiesIfAbsent(entity, List.of("orders"));
    }

    // loadJoinEntitiesIfAbsent(entity, Collection<String>, boolean) - true branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao)
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.anyCollection(),
                        ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadJoinEntitiesIfAbsent(entity, List.of("orders"), true);

        verify(dao).executor();
    }

    // loadJoinEntitiesIfAbsent(entity, Collection<String>, Executor) - non-empty
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_RunsLoad() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString(), isNull());

            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entity, "orders", null);
            verify(dao).loadJoinEntities(entity, "addresses", null);
        }
    }

    // edge: loadJoinEntitiesIfAbsent(entity, Collection<String>, Executor) - empty propNames
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_EmptyShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntitiesIfAbsent(entity, List.<String> of(), Runnable::run);
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    // loadJoinEntitiesIfAbsent(entities, Collection<String>, boolean) - false branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entities), ArgumentMatchers.anyCollection());

        dao.loadJoinEntitiesIfAbsent(entities, List.of("orders"), false);

        verify(dao).loadJoinEntitiesIfAbsent(entities, List.of("orders"));
    }

    // loadJoinEntitiesIfAbsent(entities, Collection<String>, boolean) - true branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao)
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(),
                        ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadJoinEntitiesIfAbsent(entities, List.of("orders"), true);

        verify(dao).executor();
    }

    // loadJoinEntitiesIfAbsent(entities, Collection<String>, Executor) - non-empty
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_WithExecutor_RunsLoad() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntitiesIfAbsent(entities, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntitiesIfAbsent(entities, "orders");
            verify(dao).loadJoinEntitiesIfAbsent(entities, "addresses");
        }
    }

    // edge: loadJoinEntitiesIfAbsent(entities, Collection<String>, Executor) - both empty
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_WithExecutor_BothEmpty_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), List.<String> of(), Runnable::run);
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // loadAllJoinEntitiesIfAbsent(entity) - loads all join entities if null
    @Test
    public void testloadAllJoinEntitiesIfAbsent_SingleEntity_All() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntitiesIfAbsent(entity);
        verify(dao).targetDaoInterface();
    }

    // loadAllJoinEntitiesIfAbsent(entity, boolean) - false branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_SingleEntity_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(entity);

        dao.loadAllJoinEntitiesIfAbsent(entity, false);

        verify(dao).loadAllJoinEntitiesIfAbsent(entity);
    }

    // loadAllJoinEntitiesIfAbsent(entity, boolean) - true branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_SingleEntity_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntitiesIfAbsent(entity, true);

        verify(dao).executor();
    }

    // loadAllJoinEntitiesIfAbsent(entity, Executor)
    @Test
    public void testloadAllJoinEntitiesIfAbsent_SingleEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntitiesIfAbsent(entity, Runnable::run);
        verify(dao).targetDaoInterface();
    }

    // loadAllJoinEntitiesIfAbsent(entities) - non-empty
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_All() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntitiesIfAbsent(entities);
        verify(dao).targetDaoInterface();
    }

    // edge: loadAllJoinEntitiesIfAbsent(entities) - empty entities
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_All_EmptyEntities_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntitiesIfAbsent(List.<TestEntity> of());
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // loadAllJoinEntitiesIfAbsent(entities, boolean) - false branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(entities);

        dao.loadAllJoinEntitiesIfAbsent(entities, false);

        verify(dao).loadAllJoinEntitiesIfAbsent(entities);
    }

    // loadAllJoinEntitiesIfAbsent(entities, boolean) - true branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntitiesIfAbsent(entities, true);

        verify(dao).executor();
    }

    // loadAllJoinEntitiesIfAbsent(entities, Executor) - non-empty
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        dao.loadAllJoinEntitiesIfAbsent(entities, Runnable::run);
        verify(dao).targetDaoInterface();
    }

    // edge: loadAllJoinEntitiesIfAbsent(entities, Executor) - empty entities
    @Test
    public void testloadAllJoinEntitiesIfAbsent_CollectionEntity_WithExecutor_EmptyEntities_ShortCircuits() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntitiesIfAbsent(List.<TestEntity> of(), Runnable::run);
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // deleteJoinEntities(entity, Collection<String>, boolean) - false branch
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doReturn(5).when(dao).deleteJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        int result = dao.deleteJoinEntities(entity, List.of("orders"), false);

        assertEquals(5, result);
        verify(dao).deleteJoinEntities(entity, List.of("orders"));
    }

    // deleteJoinEntities(entity, Collection<String>, boolean) - true branch
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doReturn(3).when(dao)
                .deleteJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyCollection(), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteJoinEntities(entity, List.of("orders"), true);

        assertEquals(3, result);
        verify(dao).executor();
    }

    // deleteJoinEntities(entity, Collection<String>, Executor)
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_WithExecutor() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doReturn(2).when(dao).deleteJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());

            int result = dao.deleteJoinEntities(entity, List.of("orders"), Runnable::run);

            assertEquals(2, result);
            verify(dao).deleteJoinEntities(entity, "orders");
        }
    }

    // edge: deleteJoinEntities(entity, Collection<String>, Executor) - empty propNames
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_WithExecutor_EmptyPropNames_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        int result = dao.deleteJoinEntities(entity, List.<String> of(), Runnable::run);

        assertEquals(0, result);
        verify(dao, Mockito.never()).deleteJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    // deleteJoinEntities(entities, Collection<String>, boolean) - false branch
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doReturn(5).when(dao).deleteJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyCollection());

        int result = dao.deleteJoinEntities(entities, List.of("orders"), false);

        assertEquals(5, result);
        verify(dao).deleteJoinEntities(entities, List.of("orders"));
    }

    // deleteJoinEntities(entities, Collection<String>, boolean) - true branch
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doReturn(3).when(dao)
                .deleteJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteJoinEntities(entities, List.of("orders"), true);

        assertEquals(3, result);
        verify(dao).executor();
    }

    // deleteJoinEntities(entities, Collection<String>, Executor)
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_WithExecutor() throws SQLException {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doReturn(3).when(dao).deleteJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.anyString());

            int result = dao.deleteJoinEntities(entities, List.of("orders"), Runnable::run);

            assertEquals(3, result);
            verify(dao).deleteJoinEntities(entities, "orders");
        }
    }

    // edge: deleteJoinEntities(entities, Collection<String>, Executor) - both empty
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_WithExecutor_BothEmpty_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        int result = dao.deleteJoinEntities(List.<TestEntity> of(), List.<String> of(), Runnable::run);

        assertEquals(0, result);
        verify(dao, Mockito.never()).deleteJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
    }

    // loadJoinEntitiesIfAbsent(entity, String, Collection<String>) - property is null, calls load
    @Test
    public void testloadJoinEntitiesIfAbsent_SingleEntity_PropName_SelectProps_PropertyNull() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadJoinEntities(eq(entity), eq("orders"), isNull());

        dao.loadJoinEntitiesIfAbsent(entity, "orders", null);

        verify(dao).loadJoinEntities(entity, "orders", null);
    }

    // edge: loadJoinEntitiesIfAbsent(entity, String, Collection<String>) - property is not null, skips load
    @Test
    public void testloadJoinEntitiesIfAbsent_SingleEntity_PropName_SelectProps_PropertyNotNull_Skips() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        entity.setOrders(new Object()); // non-null

        dao.loadJoinEntitiesIfAbsent(entity, "orders", null);

        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // loadJoinEntitiesIfAbsent(entities, String, Collection<String>) - all properties null, loads all
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_PropName_SelectProps_PropertyNull() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity(), new TestEntity());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq("orders"), isNull());

        dao.loadJoinEntitiesIfAbsent(entities, "orders", null);

        verify(dao).loadJoinEntities(entities, "orders", null);
    }

    @Test
    public void testLoadJoinEntitiesIfAbsentKeepsSparseMissingOwnersInOrder() throws SQLException {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity first = new TestEntity();
        final TestEntity last = new TestEntity();
        final TestEntity loaded = new TestEntity();
        loaded.setOrders(List.of());
        final List<TestEntity> owners = new ArrayList<>(List.of(first, first));
        owners.addAll(java.util.Collections.nCopies(1024, loaded));
        owners.add(last);
        owners.add(loaded);

        dao.loadJoinEntitiesIfAbsent(owners, "orders", null);

        verify(dao).loadJoinEntities(List.of(first, first, last), "orders", null);
        assertEquals(1028, owners.size());
    }

    // loadJoinEntitiesIfAbsent(entities, String, Collection<String>) - no entity has null, skips
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_PropName_SelectProps_PropertyNotNull_Skips() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity e1 = new TestEntity();
        e1.setOrders(new Object());
        List<TestEntity> entities = List.of(e1);

        dao.loadJoinEntitiesIfAbsent(entities, "orders", null);

        Mockito.verify(dao, Mockito.never())
                .loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // edge: loadJoinEntitiesIfAbsent(entities, String, Collection<String>) - empty entities
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_PropName_SelectProps_EmptyEntities() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        // With no entities, the name must still name a property of the DAO's entity class.
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();

        dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), "orders", null);

        Mockito.verify(dao, Mockito.never())
                .loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // deleteAllJoinEntities(entity)
    @Test
    public void testDeleteAllJoinEntities_SingleEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        doReturn(0).when(dao).deleteJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyCollection());

        int result = dao.deleteAllJoinEntities(entity);

        assertEquals(0, result);
        verify(dao).targetDaoInterface();
    }

    // deleteAllJoinEntities(entity, boolean) - false branch
    @Test
    public void testDeleteAllJoinEntities_SingleEntity_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doReturn(5).when(dao).deleteAllJoinEntities(entity);

        int result = dao.deleteAllJoinEntities(entity, false);

        assertEquals(5, result);
        verify(dao).deleteAllJoinEntities(entity);
    }

    // deleteAllJoinEntities(entity, boolean) - true branch
    @Test
    public void testDeleteAllJoinEntities_SingleEntity_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doReturn(3).when(dao).deleteAllJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteAllJoinEntities(entity, true);

        assertEquals(3, result);
        verify(dao).executor();
    }

    // deleteAllJoinEntities(entity, Executor)
    @Test
    public void testDeleteAllJoinEntities_SingleEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        doReturn(0).when(dao)
                .deleteJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyCollection(), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteAllJoinEntities(entity, Runnable::run);

        assertEquals(0, result);
        verify(dao).targetDaoInterface();
    }

    // deleteAllJoinEntities(entities) - non-empty
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        doReturn(0).when(dao).deleteJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection());

        int result = dao.deleteAllJoinEntities(entities);

        assertEquals(0, result);
        verify(dao).targetDaoInterface();
    }

    // edge: deleteAllJoinEntities(entities) - empty entities
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity_EmptyEntities_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        int result = dao.deleteAllJoinEntities(List.<TestEntity> of());

        assertEquals(0, result);
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // deleteAllJoinEntities(entities, boolean) - false branch
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity_InParallelFalse() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doReturn(5).when(dao).deleteAllJoinEntities(entities);

        int result = dao.deleteAllJoinEntities(entities, false);

        assertEquals(5, result);
        verify(dao).deleteAllJoinEntities(entities);
    }

    // deleteAllJoinEntities(entities, boolean) - true branch
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity_InParallelTrue_UsesExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doReturn(3).when(dao).deleteAllJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteAllJoinEntities(entities, true);

        assertEquals(3, result);
        verify(dao).executor();
    }

    // deleteAllJoinEntities(entities, Executor) - non-empty
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity_WithExecutor() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        doReturn(0).when(dao)
                .deleteJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.<java.util.concurrent.Executor> any());

        int result = dao.deleteAllJoinEntities(entities, Runnable::run);

        assertEquals(0, result);
        verify(dao).targetDaoInterface();
    }

    // edge: deleteAllJoinEntities(entities, Executor) - empty entities
    @Test
    public void testDeleteAllJoinEntities_CollectionEntity_WithExecutor_EmptyEntities_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        int result = dao.deleteAllJoinEntities(List.<TestEntity> of(), Runnable::run);

        assertEquals(0, result);
        verify(dao, Mockito.never()).targetDaoInterface();
    }

    // list(selectPropNames, Class<?>, cond) - large result triggers batch path (line 328)
    @Test
    public void testList_SingleJoinEntityClass_LargeBatch() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> largeEntities = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));

        List<TestEntity> result = dao.list(null, String.class, condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // list(selectPropNames, Collection<Class<?>>, cond) - large result triggers batch path (lines 362-366)
    @Test
    public void testList_CollectionOfJoinEntityClasses_LargeBatch() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> largeEntities = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));

        List<TestEntity> result = dao.list(null, List.of(String.class, Integer.class), condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // list(selectPropNames, boolean, cond) - large result triggers batch path (line 399)
    @Test
    public void testList_AllJoinEntities_LargeBatch() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> largeEntities = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        List<TestEntity> result = dao.list(null, true, condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // stream(selectPropNames, Class<?>, cond) - SQLException wrapped as UncheckedSQLException (lines 434-435)
    @Test
    public void testStream_SingleClass_ThrowsUncheckedSQLException() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        Mockito.doThrow(new SQLException("db error")).when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));

        assertThrows(UncheckedSQLException.class, () -> dao.stream(null, String.class, condition).toList());
    }

    // stream(selectPropNames, Collection<Class<?>>, cond) - SQLException wrapping (lines 471-472)
    @Test
    public void testStream_CollectionOfClasses_ThrowsUncheckedSQLException() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        Mockito.doThrow(new SQLException("db error")).when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));

        assertThrows(UncheckedSQLException.class, () -> dao.stream(null, List.of(String.class, Integer.class), condition).toList());
    }

    // stream(selectPropNames, boolean, cond) - SQLException wrapping (lines 509-510)
    @Test
    public void testStream_IncludeAll_ThrowsUncheckedSQLException() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        Mockito.doThrow(new SQLException("db error")).when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        assertThrows(UncheckedSQLException.class, () -> dao.stream(null, true, condition).toList());
    }

    // loadJoinEntities(T, Class<?>, Collection<String>) - full path with mocked DaoUtil (lines 560, 562-569)
    @Test
    public void testLoadJoinEntities_Entity_Class_SelectProps() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders"));
            doNothing().when(dao).loadJoinEntities(eq(entity), eq("orders"), eq(null));

            dao.loadJoinEntities(entity, String.class, null);

            verify(dao).loadJoinEntities(entity, "orders", null);
        }
    }

    // loadJoinEntities(Collection<T>, Class<?>, Collection<String>) - full path (lines 611, 613, 615, 617-624)
    @Test
    public void testLoadJoinEntities_CollectionEntity_Class_SelectProps() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders"));
            doNothing().when(dao).loadJoinEntities(eq(entities), eq("orders"), eq(null));

            dao.loadJoinEntities(entities, String.class, null);

            verify(dao).loadJoinEntities(entities, "orders", null);
        }
    }

    // loadJoinEntities(Collection<T>, Class<?>, Collection<String>) - empty entities early return (line 617-618)
    @Test
    public void testLoadJoinEntities_CollectionEntity_Class_SelectProps_EmptyEntities() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntities(List.<TestEntity> of(), String.class, null);

        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // loadJoinEntitiesIfAbsent(T, Class<?>, Collection<String>) - full path (lines 1082, 1084, 1086, 1088-1091)
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_Class_SelectProps() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders"));
            doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), eq("orders"), eq(null));

            dao.loadJoinEntitiesIfAbsent(entity, String.class, null);

            verify(dao).loadJoinEntitiesIfAbsent(entity, "orders", null);
        }
    }

    // loadJoinEntitiesIfAbsent(Collection<T>, Class<?>, Collection<String>) - full path with multiple props (lines 1136-1154)
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_Class_SelectProps() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            // Keep the routing callback live while stubbing the join metadata.
            daoUtil.when(() -> DaoUtil.callPinned(ArgumentMatchers.same(dao), ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders", "addresses"));
            doNothing().when(dao)
                    .loadJoinEntitiesIfAbsent(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());

            dao.loadJoinEntitiesIfAbsent(entities, String.class, null);

            verify(dao).loadJoinEntitiesIfAbsent(entities, "orders", null);
            verify(dao).loadJoinEntitiesIfAbsent(entities, "addresses", null);
        }
    }

    // loadJoinEntitiesIfAbsent(Collection<T>, Class<?>, Collection<String>) - empty entities early return
    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_Class_SelectProps_EmptyEntities() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), String.class, null);

        Mockito.verify(dao, Mockito.never())
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    // deleteJoinEntities(T, Class<?>) - single propName path (lines 1587-1588)
    @Test
    public void testDeleteJoinEntities_Entity_Class_SingleProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders"));
            doReturn(5).when(dao).deleteJoinEntities(entity, "orders");

            int result = dao.deleteJoinEntities(entity, String.class);

            assertEquals(5, result);
            verify(dao).deleteJoinEntities(entity, "orders");
        }
    }

    // deleteJoinEntities(T, Class<?>) - multi propName transaction path (lines 1589-1604)
    @Test
    public void testDeleteJoinEntities_Entity_Class_MultiProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class);
             MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders", "addresses"));
            daoUtil.when(() -> DaoUtil.getReadOps(dao)).thenReturn(dao);
            // The scope is ended and dataSource is pinned through DaoUtil, which is mocked here.
            daoUtil.when(() -> DaoUtil.rollbackIfNotCommitted(ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.withPinnedDataSource(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
            doReturn(3).when(dao).deleteJoinEntities(entity, "orders");
            doReturn(4).when(dao).deleteJoinEntities(entity, "addresses");

            int result = dao.deleteJoinEntities(entity, String.class);

            assertEquals(7, result);
            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    @Test
    public void testDeleteJoinEntities_Entity_Class_MultiProp_ThrowsOnOverflow() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class);
             MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders", "addresses"));
            daoUtil.when(() -> DaoUtil.getReadOps(dao)).thenReturn(dao);
            // The scope is ended and dataSource is pinned through DaoUtil, which is mocked here.
            daoUtil.when(() -> DaoUtil.rollbackIfNotCommitted(ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.withPinnedDataSource(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
            doReturn(Integer.MAX_VALUE).when(dao).deleteJoinEntities(entity, "orders");
            doReturn(1).when(dao).deleteJoinEntities(entity, "addresses");

            assertThrows(ArithmeticException.class, () -> dao.deleteJoinEntities(entity, String.class));

            verify(tran, Mockito.never()).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    // deleteJoinEntities(Collection<T>, Class<?>) - single propName path
    @Test
    public void testDeleteJoinEntities_CollectionEntity_Class_SingleProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders"));
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            doReturn(5).when(dao).deleteJoinEntities(entities, "orders");

            int result = dao.deleteJoinEntities(entities, String.class);

            assertEquals(5, result);
            verify(dao).deleteJoinEntities(entities, "orders");
        }
    }

    // deleteJoinEntities(Collection<T>, Class<?>) - empty entities early return (line 1633-1634)
    @Test
    public void testDeleteJoinEntities_CollectionEntity_Class_EmptyEntities_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        int result = dao.deleteJoinEntities(List.<TestEntity> of(), String.class);

        assertEquals(0, result);
    }

    // deleteJoinEntities(Collection<T>, Class<?>) - multi propName transaction path
    @Test
    public void testDeleteJoinEntities_CollectionEntity_Class_MultiProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestJoinDao.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.targetTableName()).thenReturn("test");
        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class);
             MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("orders", "addresses"));
            daoUtil.when(() -> DaoUtil.getReadOps(dao)).thenReturn(dao);
            // The scope is ended and dataSource is pinned through DaoUtil, which is mocked here.
            daoUtil.when(() -> DaoUtil.rollbackIfNotCommitted(ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.withPinnedDataSource(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenCallRealMethod();
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            doReturn(2).when(dao).deleteJoinEntities(entities, "orders");
            doReturn(3).when(dao).deleteJoinEntities(entities, "addresses");

            int result = dao.deleteJoinEntities(entities, String.class);

            assertEquals(5, result);
            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    // deleteJoinEntities(T, Collection<String>) - empty propNames (line 1757-1758)
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_EmptyPropNames_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        int result = dao.deleteJoinEntities(entity, List.<String> of());

        assertEquals(0, result);
    }

    // deleteJoinEntities(T, Collection<String>) - single propName path (lines 1761-1762)
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_SingleProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doReturn(5).when(dao).deleteJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyString());

        int result = dao.deleteJoinEntities(entity, List.of("orders"));

        assertEquals(5, result);
        verify(dao).deleteJoinEntities(entity, "orders");
    }

    // deleteJoinEntities(T, Collection<String>) - multi propName transaction path (lines 1764-1778)
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_MultiProp() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
                doReturn(3).when(dao).deleteJoinEntities(entity, "orders");
                doReturn(4).when(dao).deleteJoinEntities(entity, "addresses");

                int result = dao.deleteJoinEntities(entity, List.of("orders", "addresses"));

                assertEquals(7, result);
                verify(tran).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    @Test
    public void testDeleteJoinEntities_Entity_PropNames_MultiProp_ThrowsOnOverflow() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
                doReturn(Integer.MAX_VALUE).when(dao).deleteJoinEntities(entity, "orders");
                doReturn(1).when(dao).deleteJoinEntities(entity, "addresses");

                assertThrows(ArithmeticException.class, () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses")));

                verify(tran, Mockito.never()).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    // deleteJoinEntities(Collection<T>, Collection<String>) - empty entities or propNames (lines 1862-1863)
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_EmptyEntities_ReturnsZero() throws SQLException {
        // The names are checked also with no entities; this mocked DAO has no join metadata, so the check is stubbed out.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

            int result = dao.deleteJoinEntities(List.<TestEntity> of(), List.of("orders"));

            assertEquals(0, result);
        }
    }

    // deleteJoinEntities(Collection<T>, Collection<String>) - empty propNames
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_EmptyPropNames_ReturnsZero() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        int result = dao.deleteJoinEntities(entities, List.<String> of());

        assertEquals(0, result);
    }

    // deleteJoinEntities(Collection<T>, Collection<String>) - single propName path (lines 1866-1867)
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_SingleProp() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doReturn(5).when(dao).deleteJoinEntities(entities, "orders");

        int result = dao.deleteJoinEntities(entities, List.of("orders"));

        assertEquals(5, result);
        verify(dao).deleteJoinEntities(entities, "orders");
    }

    // deleteJoinEntities(Collection<T>, Collection<String>) - multi propName transaction path (lines 1869-1883)
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_MultiProp() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
                doReturn(2).when(dao).deleteJoinEntities(entities, "orders");
                doReturn(3).when(dao).deleteJoinEntities(entities, "addresses");

                int result = dao.deleteJoinEntities(entities, List.of("orders", "addresses"));

                assertEquals(5, result);
                verify(tran).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    @Test
    public void testDeleteJoinEntities_Entities_PropNames_MultiProp_ThrowsOnOverflow() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
                doReturn(Integer.MAX_VALUE).when(dao).deleteJoinEntities(entities, "orders");
                doReturn(1).when(dao).deleteJoinEntities(entities, "addresses");

                assertThrows(ArithmeticException.class, () -> dao.deleteJoinEntities(entities, List.of("orders", "addresses")));

                verify(tran, Mockito.never()).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    // Multi-property deleteJoinEntities preserves the primary delete failure when transaction rollback also fails,
    // attaching the rollback failure as a suppressed exception.
    @Test
    @Tag("2025")
    public void testDeleteJoinEntities_MultiProp_PreservesPrimaryFailureWhenRollbackFails() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

                final SQLException primary = new SQLException("primary delete failure");
                Mockito.doThrow(primary).when(dao).deleteJoinEntities(entity, "orders");
                Mockito.doThrow(new UncheckedSQLException(new SQLException("rollback failed"))).when(tran).rollbackIfNotCommitted();

                final SQLException thrown = assertThrows(SQLException.class, () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses")));

                assertSame(primary, thrown, "the primary delete failure must propagate, not the rollback failure");
                assertEquals(1, thrown.getSuppressed().length, "the rollback failure should be attached as suppressed");
            }
        }
    }

    @Test
    public void testDeleteJoinEntities_MultiProp_IgnoresSelfSuppressionFromRollback() throws SQLException {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            final TestEntity entity = new TestEntity();
            final DataSource dataSource = Mockito.mock(DataSource.class);
            final SqlTransaction tran = Mockito.mock(SqlTransaction.class);
            final IllegalStateException primary = new IllegalStateException("same delete and rollback failure");

            when(dao.dataSource()).thenReturn(dataSource);
            Mockito.doThrow(primary).when(dao).deleteJoinEntities(entity, "orders");
            Mockito.doThrow(primary).when(tran).rollbackIfNotCommitted();

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

                final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                        () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses")));

                assertSame(primary, thrown);
                assertEquals(0, thrown.getSuppressed().length);
            }
        }
    }

    // deleteJoinEntities(Collection<T>, Class<?>) — empty input is a no-op that short-circuits before prop-name
    // resolution. This documents the contract the unchecked twin must match (see UncheckedJoinEntityHelper).
    @Test
    public void testDeleteJoinEntities_EntitiesByClass_EmptyShortCircuitsBeforePropLookup() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(new ArrayList<>());

            int result = dao.deleteJoinEntities(new ArrayList<>(), String.class);

            assertEquals(0, result);
            daoUtil.verify(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()),
                    Mockito.never());
        }
    }

    // Validate every entity before looking up a property or invoking a getter on an earlier entity.
    @Test
    @Tag("2025")
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_NullFirstElement_ThrowsIae() throws SQLException {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = new ArrayList<>();
        entities.add(null);
        entities.add(new TestEntity());

        IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, "orders", null));
        assertTrue(iae.getMessage().contains("first element"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, "", null)).getMessage().contains("first element"));

        entities.remove(0);
        TestEntity first = Mockito.spy(entities.get(0));
        entities.set(0, first);
        entities.add(null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, "", null)).getMessage().contains("entities"));
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, "missing", null)).getMessage().contains("entities"));
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, "orders", null)).getMessage().contains("entities"));
        Mockito.verify(first, Mockito.never()).getOrders();

        // With no entities, the name must still name a property of the DAO's entity class.
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();
        dao.loadJoinEntitiesIfAbsent((Collection<TestEntity>) null, "orders", null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), "missing", null));
        dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), "orders", null);

        Mockito.verify(dao, Mockito.never())
                .loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testCustomExecutorOverloads_RejectNullBeforeShortCircuiting() {
        TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Collection<TestEntity> entities = List.of();
        Collection<String> propNames = List.of();
        Executor executor = null;

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(entity, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(entities, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entity, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entity, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(entities, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entity, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(entity, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(entities, propNames, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entity, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, executor));
    }

    // The Collection+Class overloads must reject a null joinEntityClass naming the PUBLIC parameter instead of
    // letting JoinInfo surface its internal joinPropEntityClass name - and, per the validate-before-early-return
    // policy, it is rejected even for an empty collection.
    @Test
    @Tag("2025")
    public void testCollectionByClassOverloads_NullClassNamesJoinEntityClass() throws SQLException {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> oneEntity = List.of(new TestEntity());

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(oneEntity, (Class<?>) null)).getMessage()
                .contains("joinEntityClass"));
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(oneEntity, (Class<?>) null)).getMessage().contains("joinEntityClass"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(oneEntity, (Class<?>) null)).getMessage()
                .contains("joinEntityClass"));

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(List.<TestEntity> of(), (Class<?>) null)).getMessage()
                .contains("joinEntityClass"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(List.<TestEntity> of(), (Class<?>) null)).getMessage()
                .contains("joinEntityClass"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), (Class<?>) null)).getMessage()
                .contains("joinEntityClass"));
    }

    // A null element in joinEntityClasses is rejected up front, naming the public parameter, regardless of the
    // selection or of whether any row matches (it used to fail only when join metadata was needed, as
    // JoinInfo's internal 'joinPropEntityClass', or not at all when nothing matched).
    @Test
    public void testCollectionOfClassesOverloads_NullElementRejectedEagerly() {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<Class<?>> classes = java.util.Arrays.asList(String.class, null);

        for (final Collection<String> selectPropNames : java.util.Arrays.<Collection<String>> asList(null, List.of("id"))) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.findFirst(selectPropNames, classes, cond)).getMessage()
                    .contains("joinEntityClasses"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.findOnlyOne(selectPropNames, classes, cond)).getMessage()
                    .contains("joinEntityClasses"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.list(selectPropNames, classes, cond)).getMessage().contains("joinEntityClasses"));
            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> dao.stream(selectPropNames, classes, cond)).getMessage().contains("joinEntityClasses"));
        }

        Mockito.verifyNoInteractions(cond);
    }

    // Inside a transaction, executor delete overloads run sequentially in one scope, stopping at the first failure
    // and marking the transaction rollback-only.
    @SuppressWarnings("deprecation")
    @Test
    public void testDeleteJoinEntities_WithExecutor_InATransaction_StopsAtTheFirstFailure() throws Exception {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            final DataSource dataSource = Mockito.mock(DataSource.class);
            final java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);

            final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            doReturn(dataSource).when(dao).dataSource();
            final TestEntity entity = new TestEntity();
            final SQLException failure = new SQLException("orders are still referenced");
            Mockito.doThrow(failure).when(dao).deleteJoinEntities(entity, "orders");
            final List<Runnable> submitted = new ArrayList<>();
            // Runs what it is given, so that a delete handed to it shows (instead of waiting forever for its future).
            final Executor executor = command -> {
                submitted.add(command);
                command.run();
            };

            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

            try {
                assertSame(failure, assertThrows(SQLException.class, () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses"), executor)));
                verify(dao, Mockito.never()).deleteJoinEntities(entity, "addresses");
                assertTrue(submitted.isEmpty(), "no task went to the executor");
                assertEquals(com.landawn.abacus.jdbc.SqlTransaction.Status.MARKED_ROLLBACK, tran.status());

                // The collection overload too.
                Mockito.doThrow(failure).when(dao).deleteJoinEntities(List.of(entity), "orders");
                assertSame(failure, assertThrows(SQLException.class, () -> dao.deleteJoinEntities(List.of(entity), List.of("orders", "addresses"), executor)));
                verify(dao, Mockito.never()).deleteJoinEntities(List.of(entity), "addresses");
                assertTrue(submitted.isEmpty());
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }
    }

    // When JdbcUtil.isInTransaction throws (so an active transaction cannot be ruled out), parallel join tasks run on the calling thread.
    @Test
    public void testParallelJoinTasks_RunOnTheCallingThreadWhenATransactionCantBeRuledOut() throws SQLException {
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class);
             MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.isInTransaction(ArgumentMatchers.any())).thenThrow(new IllegalStateException("ownership unknown"));
            final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            doReturn(Mockito.mock(DataSource.class)).when(dao).dataSource();
            final TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());
            final List<Runnable> submitted = new ArrayList<>();

            dao.loadJoinEntities(entity, List.of("orders", "addresses"), submitted::add);

            assertTrue(submitted.isEmpty(), "nothing went to the executor");
            verify(dao).loadJoinEntities(entity, "orders");
            verify(dao).loadJoinEntities(entity, "addresses");
        }
    }

    @Test
    public void testJoinClassSelectionSurvivesParentLookupCallbacks() throws SQLException {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();
        final List<TestEntity> entities = List.of(entity);
        final Condition cond = Mockito.mock(Condition.class);
        final List<Class<?>> single = new ArrayList<>(List.of(String.class));
        final Collection<Class<?>> several = new LinkedHashSet<>(List.of(String.class, Integer.class));

        when(dao.findFirst((Collection<String>) null, cond)).thenAnswer(call -> {
            single.set(0, Long.class);
            return Optional.of(entity);
        });
        when(dao.list((Collection<String>) null, cond)).thenAnswer(call -> {
            several.clear();
            return entities;
        });
        doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.<Class<?>> any());
        doNothing().when(dao).loadJoinEntities(eq(entities), ArgumentMatchers.<Class<?>> any());

        assertSame(entity, dao.findFirst(null, single, cond).orElseThrow());
        assertSame(entities, dao.list(null, several, cond));
        verify(dao).loadJoinEntities(entity, String.class);
        verify(dao).loadJoinEntities(entities, String.class);
        verify(dao).loadJoinEntities(entities, Integer.class);
    }

    @Test
    public void testDuplicateJoinClassesAndPropNames_AreDeduplicated() throws SQLException {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();
        final List<TestEntity> entities = List.of(entity);
        final Condition cond = Mockito.mock(Condition.class);
        final List<Class<?>> dupClasses = List.of(String.class, Integer.class, String.class);

        when(dao.findFirst((Collection<String>) null, cond)).thenReturn(Optional.of(entity));
        when(dao.findOnlyOne((Collection<String>) null, cond)).thenReturn(Optional.of(entity));
        when(dao.list((Collection<String>) null, cond)).thenReturn(entities);
        when(dao.stream((Collection<String>) null, cond)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));
        doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.<Class<?>> any());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());

        dao.findFirst(null, dupClasses, cond);
        dao.findOnlyOne(null, dupClasses, cond);
        dao.list(null, dupClasses, cond);
        dao.stream(null, dupClasses, cond).toList();

        verify(dao, Mockito.times(2)).loadJoinEntities(entity, String.class);
        verify(dao, Mockito.times(2)).loadJoinEntities(entity, Integer.class);
        verify(dao, Mockito.times(2)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao, Mockito.times(2)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));

        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            final TestJoinDao propDao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
            doReturn(Mockito.mock(DataSource.class)).when(propDao).dataSource();
            doNothing().when(propDao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());
            doNothing().when(propDao).loadJoinEntities(eq(entities), ArgumentMatchers.anyString());
            doReturn(4).when(propDao).deleteJoinEntities(entity, "orders");
            doReturn(6).when(propDao).deleteJoinEntities(entities, "orders");

            final List<String> dupProps = List.of("orders", "orders");
            final List<Runnable> submitted = new ArrayList<>();
            final Executor countingExecutor = command -> {
                submitted.add(command);
                command.run();
            };

            propDao.loadJoinEntities(entity, dupProps);
            propDao.loadJoinEntities(entities, dupProps);
            propDao.loadJoinEntities(entity, dupProps, countingExecutor);
            propDao.loadJoinEntities(entities, dupProps, countingExecutor);

            assertEquals(4, propDao.deleteJoinEntities(entity, dupProps));
            assertEquals(6, propDao.deleteJoinEntities(entities, dupProps));
            assertEquals(4, propDao.deleteJoinEntities(entity, dupProps, countingExecutor));
            assertEquals(6, propDao.deleteJoinEntities(entities, dupProps, countingExecutor));

            assertEquals(4, submitted.size(), "each duplicate-name Executor call must submit 1 deduplicated task instead of 2");
            verify(propDao, Mockito.times(2)).loadJoinEntities(entity, "orders");
            verify(propDao, Mockito.times(2)).loadJoinEntities(entities, "orders");
            verify(propDao, Mockito.times(2)).deleteJoinEntities(entity, "orders");
            verify(propDao, Mockito.times(2)).deleteJoinEntities(entities, "orders");
        }
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_RejectsNonCanonicalPropertyNameEvenWhenLoadedOrEmpty() {
        final TestJoinDao dao = Mockito.mock(TestJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();
        final TestEntity loaded = new TestEntity();
        loaded.setOrders("alreadyLoaded");

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(loaded, "ORDERS", null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), "ORDERS", null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.<TestEntity> of(), "ORDERS", null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(loaded, List.of("ORDERS")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(loaded, List.of("ORDERS"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("ORDERS")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("ORDERS"), Runnable::run));
    }

    // =========================================================================
    // DataSource routing, snapshot isolation, and callback-mutation protection
    // =========================================================================

    private interface RoutedParentDao extends Dao<RoutedParent, RoutedParentDao>, JoinEntityHelper<RoutedParent, RoutedParentDao> {
    }

    private interface RoutedParentCrudDao
            extends CrudDao<RoutedParent, Long, RoutedParentCrudDao>, CrudJoinEntityHelper<RoutedParent, Long, RoutedParentCrudDao> {
    }

    private interface RoutedUncheckedParentDao
            extends UncheckedDao<RoutedParent, RoutedUncheckedParentDao>, UncheckedJoinEntityHelper<RoutedParent, RoutedUncheckedParentDao> {
    }

    @Data
    public static class RoutedParent {
        @Id
        private long id = 7;
        @JoinedBy("id=creatorId")
        private List<RoutedTask> created;
        @JoinedBy("id=assigneeId")
        private List<RoutedTask> assigned;
        @JoinedBy("id=parentId")
        private RoutedDetails details;
    }

    @Data
    public static class RoutedTask {
        @Id
        private long id;
        private long creatorId;
        private long assigneeId;
    }

    @Data
    public static class RoutedDetails {
        @Id
        private long parentId;
    }

    @Nested
    @SuppressWarnings("deprecation")
    class RoutingAndSnapshotTests {
        private final RoutedParentDao dao = mock(RoutedParentDao.class, CALLS_REAL_METHODS);
        private final DataSource source = mock(DataSource.class);
        private final RoutedParent parent = new RoutedParent();
        private final List<RoutedParent> parents = List.of(parent);
        private final Executor executor = mock(Executor.class);
        private final List<String> names = List.of("created", "assigned");

        RoutingAndSnapshotTests() {
            doReturn(RoutedParent.class).when(dao).targetEntityClass();
            doReturn(RoutedParentDao.class).when(dao).targetDaoInterface();
            doReturn("parent").when(dao).targetTableName();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void multiJoinDeletesRequireADataSourceBeforeDispatch(final boolean unchecked) throws SQLException {
            final JoinEntityDeleteOps<RoutedParent, ?> target = unchecked ? mock(RoutedUncheckedParentDao.class, CALLS_REAL_METHODS) : dao;
            doReturn(RoutedParent.class).when(target).targetEntityClass();
            doReturn(unchecked ? RoutedUncheckedParentDao.class : RoutedParentDao.class).when(target).targetDaoInterface();
            doReturn("parent").when(target).targetTableName();
            doReturn(null).when((DaoBase<RoutedParent, ?>) target).dataSource();
            doReturn(executor).when(target).executor();

            assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parent, RoutedTask.class));
            assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parents, RoutedTask.class));
            assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parent, names, true));
            assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parents, names, true));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent, true));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents, true));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent, executor));
            assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents, executor));
            verifyNoInteractions(executor);
            verify(target, never()).deleteJoinEntities(eq(parent), nullable(String.class));
            verify(target, never()).deleteJoinEntities(eq(parents), nullable(String.class));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void loadByType_pinsOneRouteForBothRelationshipsAndAlwaysReleasesIt(final boolean fail) throws SQLException {
            final List<String> selection = List.of("id");
            final SQLException failure = new SQLException("second load failed");
            doReturn(source).when(dao).dataSource();
            for (final String name : names) {
                doAnswer(invocation -> {
                    assertSame(source, DaoUtil.pinnedDataSource(dao));
                    if (fail && "assigned".equals(name)) {
                        throw failure;
                    }
                    return null;
                }).when(dao).loadJoinEntities(parents, name, selection);
            }

            if (fail) {
                assertSame(failure, assertThrows(SQLException.class, () -> dao.loadJoinEntities(parents, RoutedTask.class, selection)));
            } else {
                dao.loadJoinEntities(parents, RoutedTask.class, selection);
            }
            verify(dao).dataSource();
            verify(dao).loadJoinEntities(parents, "created", selection);
            verify(dao).loadJoinEntities(parents, "assigned", selection);
            assertNull(DaoUtil.pinnedDataSource(dao));
        }

        @Test
        void loadIfAbsentByType_pinsBothMissingRelationshipsForTheBatch() throws SQLException {
            doReturn(source).when(dao).dataSource();
            for (final String name : names) {
                doAnswer(invocation -> {
                    assertSame(source, DaoUtil.pinnedDataSource(dao));
                    return null;
                }).when(dao).loadJoinEntitiesIfAbsent(parents, name, null);
            }

            dao.loadJoinEntitiesIfAbsent(parents, RoutedTask.class, null);

            verify(dao).loadJoinEntitiesIfAbsent(parents, "created", null);
            verify(dao).loadJoinEntitiesIfAbsent(parents, "assigned", null);
            verify(dao).dataSource();
            assertNull(DaoUtil.pinnedDataSource(dao));
        }

        @Test
        void uncheckedLoadByType_pinsBothRelationshipsForTheSameEntity() {
            final RoutedUncheckedParentDao unchecked = mock(RoutedUncheckedParentDao.class, CALLS_REAL_METHODS);
            doReturn(RoutedParent.class).when(unchecked).targetEntityClass();
            doReturn(RoutedUncheckedParentDao.class).when(unchecked).targetDaoInterface();
            doReturn("parent").when(unchecked).targetTableName();
            doReturn(source).when(unchecked).dataSource();
            final List<String> selection = List.of("id");
            for (final String name : names) {
                doAnswer(invocation -> {
                    assertSame(source, DaoUtil.pinnedDataSource(unchecked));
                    return null;
                }).when(unchecked).loadJoinEntities(parent, name, selection);
            }

            unchecked.loadJoinEntities(parent, RoutedTask.class, selection);

            verify(unchecked).loadJoinEntities(parent, "created", selection);
            verify(unchecked).loadJoinEntities(parent, "assigned", selection);
            verify(unchecked).dataSource();
            assertNull(DaoUtil.pinnedDataSource(unchecked));
        }

        @Test
        void loadIfAbsentByType_singleRelationshipDelegatesWithoutLookingUpARoute() throws SQLException {
            final List<String> selection = List.of("parentId");
            doNothing().when(dao).loadJoinEntitiesIfAbsent(parents, "details", selection);
            dao.loadJoinEntitiesIfAbsent(parents, RoutedDetails.class, selection);
            verify(dao).loadJoinEntitiesIfAbsent(parents, "details", selection);
            verify(dao, never()).dataSource();
        }

        @Test
        void absentJoins_preserveUnknownNamesForValidationAndSkipLoadedProperties() {
            final List<String> requested = List.of("unknown", "created", "assigned", "details");
            final List<String> single = new ArrayList<>();
            final List<String> batch = new ArrayList<>();
            parent.setCreated(List.of(new RoutedTask()));

            assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, requested, parent, single));
            assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, requested, parents, batch));

            assertEquals(List.of("unknown", "assigned", "details"), single);
            assertEquals(single, batch);
            verify(dao, never()).dataSource();
        }

        @Test
        void loadIfAbsent_skipsAlreadyPopulatedRelationshipsForListsAndSets() throws SQLException {
            final RoutedParent known = new RoutedParent();
            known.setCreated(List.of());
            known.setAssigned(List.of());
            final List<String> selection = List.of("id");
            doNothing().when(dao).loadJoinEntities(parents, "created", selection);

            dao.loadJoinEntitiesIfAbsent(List.of(parent, known, known), "created", selection);
            verify(dao).loadJoinEntities(parents, "created", selection);
            dao.loadJoinEntitiesIfAbsent(Set.of(known), "assigned", selection);
            dao.loadJoinEntitiesIfAbsent(List.of(known), RoutedTask.class, selection);
            verify(dao, never()).loadJoinEntities(List.of(known), "assigned", selection);
            verify(dao, never()).dataSource();
        }

        @Test
        void emptyRequests_skipRoutingButStillValidateRequestedProperties() throws SQLException {
            JoinEntityReadOps.checkJoinEntityPropNames(dao, List.of());
            verifyNoInteractions(dao);
            final List<RoutedParent> empty = List.of();
            dao.loadJoinEntities(empty, List.of(), executor);
            assertEquals(0, dao.deleteJoinEntities(empty, List.of()));
            assertEquals(0, dao.deleteJoinEntities(empty, names, executor));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(empty, List.of("missing"), executor));
            verify(dao, never()).dataSource();
            verifyNoInteractions(executor);
        }

        @Test
        void emptyOwnerSnapshotStillValidatesExplicitRelationshipNames() {
            assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(emptyingOwners(), List.of("missing")));
            verify(dao, never()).dataSource();
        }

        @ParameterizedTest
        @ValueSource(strings = { "load", "loadAbsent", "delete", "deleteNames", "loadAll", "loadAllAbsent", "deleteAll", "loadAllAsync", "loadAllAbsentAsync",
                "deleteAllAsync" })
        void emptyOwnerSnapshotNeedsNoJoinWork(final String operation) throws SQLException {
            final List<RoutedParent> owners = emptyingOwners();
            switch (operation) {
                case "load" -> dao.loadJoinEntities(owners, RoutedTask.class, List.of("id"));
                case "loadAbsent" -> dao.loadJoinEntitiesIfAbsent(owners, RoutedTask.class, List.of("id"));
                case "delete" -> assertEquals(0, dao.deleteJoinEntities(owners, RoutedTask.class));
                case "deleteNames" -> assertEquals(0, dao.deleteJoinEntities(owners, names));
                case "loadAll" -> dao.loadAllJoinEntities(owners);
                case "loadAllAbsent" -> dao.loadAllJoinEntitiesIfAbsent(owners);
                case "deleteAll" -> assertEquals(0, dao.deleteAllJoinEntities(owners));
                case "loadAllAsync" -> dao.loadAllJoinEntities(owners, executor);
                case "loadAllAbsentAsync" -> dao.loadAllJoinEntitiesIfAbsent(owners, executor);
                case "deleteAllAsync" -> assertEquals(0, dao.deleteAllJoinEntities(owners, executor));
                default -> throw new AssertionError(operation);
            }

            assertTrue(owners.isEmpty());
            if (!"deleteNames".equals(operation)) {
                verify(dao, never()).targetEntityClass();
            }
            verify(dao, never()).dataSource();
            verifyNoInteractions(executor);
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void emptyPropertySnapshotSkipsDispatchAndRouting(final boolean batch, final boolean async) throws SQLException {
            final List<String> load = emptying(List.of("created"));
            final List<String> absent = emptying(List.of("created"));
            final List<String> delete = emptying(List.of("created"));
            if (batch) {
                if (async) {
                    dao.loadJoinEntities(parents, load, executor);
                    dao.loadJoinEntitiesIfAbsent(parents, absent, executor);
                    assertEquals(0, dao.deleteJoinEntities(parents, delete, executor));
                } else {
                    dao.loadJoinEntities(parents, load);
                    dao.loadJoinEntitiesIfAbsent(parents, absent);
                    assertEquals(0, dao.deleteJoinEntities(parents, delete));
                }
            } else if (async) {
                dao.loadJoinEntities(parent, load, executor);
                dao.loadJoinEntitiesIfAbsent(parent, absent, executor);
                assertEquals(0, dao.deleteJoinEntities(parent, delete, executor));
            } else {
                dao.loadJoinEntities(parent, load);
                dao.loadJoinEntitiesIfAbsent(parent, absent);
                assertEquals(0, dao.deleteJoinEntities(parent, delete));
            }

            assertTrue(load.isEmpty() && absent.isEmpty() && delete.isEmpty());
            verify(dao, never()).loadJoinEntities(eq(parent), nullable(String.class));
            verify(dao, never()).loadJoinEntities(eq(parents), nullable(String.class));
            verify(dao, never()).deleteJoinEntities(eq(parent), nullable(String.class));
            verify(dao, never()).deleteJoinEntities(eq(parents), nullable(String.class));
            verify(dao, never()).targetEntityClass();
            verify(dao, never()).dataSource();
            verifyNoInteractions(executor);
        }

        @Test
        void emptyPropertySnapshotStillRejectsNullOwners() {
            final List<RoutedParent> invalid = Collections.singletonList(null);
            final List<String> one = List.of("created");
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(invalid, emptying(one)));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(invalid, emptying(one), executor));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(invalid, emptying(one)));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(invalid, emptying(one), executor));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(invalid, emptying(one)));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(invalid, emptying(one), executor));
            verify(dao, never()).dataSource();
            verifyNoInteractions(executor);
        }

        @Test
        void emptyPropertySelectionValidatesOnlyOwnersStillPresentWhenIterationStarts() throws SQLException {
            final List<RoutedParent> live = new ArrayList<>(parents) {
                @Override
                public java.util.Iterator<RoutedParent> iterator() {
                    clear();
                    return super.iterator();
                }
            };
            dao.loadJoinEntities(live, List.of());
            assertTrue(live.isEmpty());
            live.add(parent);
            assertEquals(0, dao.deleteJoinEntities(live, List.of(), executor));
            assertTrue(live.isEmpty());
            dao.loadJoinEntities((Collection<RoutedParent>) null, List.of());
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(Arrays.asList(parent, null), List.of()));
            verify(dao, never()).dataSource();
            verifyNoInteractions(executor);
        }

        @Test
        void snapshotNameHelperNeverReturnsTheCallersCollection() {
            assertEquals(List.of(), JoinEntityReadOps.snapshotJoinEntityPropNames(null));
            final List<String> values = new ArrayList<>();
            final Collection<String> emptySnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(values);
            assertNotSame(values, emptySnapshot);
            assertTrue(emptySnapshot.isEmpty());

            values.add("created");
            final Collection<String> singleton = JoinEntityReadOps.snapshotJoinEntityPropNames(values);
            assertNotSame(values, singleton);
            values.add("assigned");
            assertEquals(List.of("created"), List.copyOf(singleton));
            assertTrue(emptySnapshot.isEmpty());

            values.add("created");
            assertEquals(names, List.copyOf(JoinEntityReadOps.snapshotJoinEntityPropNames(values)));
            assertEquals(3, values.size());
        }

        @Test
        void growingSingletonSelectionStillDeduplicatesTheSnapshotInEncounterOrder() throws SQLException {
            doReturn(source).when(dao).dataSource();
            final List<String> loaded = new ArrayList<>();
            for (final String name : names) {
                doAnswer(invocation -> {
                    loaded.add(name);
                    return null;
                }).when(dao).loadJoinEntities(parent, name);
            }
            dao.loadJoinEntities(parent, growing("created", "assigned"));
            assertEquals(names, loaded);
        }

        @Test
        void growingSingletonClassSelectionStillDeduplicatesTheSnapshotInEncounterOrder() {
            assertEquals(List.of(RoutedTask.class, RoutedParent.class),
                    List.copyOf(JoinEntityReadOps.distinctJoinEntityClasses(growing(RoutedTask.class, RoutedParent.class))));
        }

        private <E> List<E> growing(final E first, final E second) {
            return new ArrayList<>(List.of(first)) {
                @Override
                public Object[] toArray() {
                    add(second);
                    add(first);
                    return super.toArray();
                }
            };
        }

        private List<RoutedParent> emptyingOwners() {
            return emptying(parents);
        }

        private <E> List<E> emptying(final List<E> initial) {
            return new ArrayList<>(initial) {
                @Override
                public Object[] toArray() {
                    clear();
                    return super.toArray();
                }
            };
        }

        @Test
        void deleteRouting_cannotReplaceValidatedPropertiesWithAnUnrequestedRelationship() throws SQLException {
            final Set<String> requested = new LinkedHashSet<>(names);
            doAnswer(invocation -> {
                requested.clear();
                requested.add("details");
                return source;
            }).when(dao).dataSource();
            doReturn(1).when(dao).deleteJoinEntities(parents, "created");
            doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

            assertEquals(3, dao.deleteJoinEntities(parents, requested, Runnable::run));

            verify(dao, never()).deleteJoinEntities(parents, "details");
        }

        @ParameterizedTest
        @ValueSource(strings = { "type", "names", "executor" })
        void deleteRouting_cannotSubstituteAnUnrequestedOwner(final String overload) throws SQLException {
            final Connection connection = mock(Connection.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            final List<RoutedParent> requested = new ArrayList<>(parents);
            final RoutedParent replacement = new RoutedParent();
            replacement.setId(99);
            doAnswer(invocation -> {
                requested.set(0, replacement);
                return source;
            }).when(dao).dataSource();
            doReturn(1).when(dao).deleteJoinEntities(parents, "created");
            doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

            final int deleted = switch (overload) {
                case "type" -> dao.deleteJoinEntities(requested, RoutedTask.class);
                case "names" -> dao.deleteJoinEntities(Collections.unmodifiableList(requested), names);
                default -> dao.deleteJoinEntities(requested, names, Runnable::run);
            };

            assertSame(replacement, requested.get(0));
            assertEquals(3, deleted);
            verify(dao).deleteJoinEntities(parents, "created");
            verify(dao).deleteJoinEntities(parents, "assigned");
        }

        @Test
        void defaultExecutorLookup_cannotChangeRequestedDeleteOwnersOrNames() throws SQLException {
            final List<RoutedParent> requested = new ArrayList<>(parents);
            final List<String> properties = new ArrayList<>(names);
            doAnswer(invocation -> {
                requested.clear();
                properties.clear();
                return (Executor) Runnable::run;
            }).when(dao).executor();
            doReturn(source).when(dao).dataSource();
            doReturn(1).when(dao).deleteJoinEntities(parents, "created");
            doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

            assertEquals(3, dao.deleteJoinEntities(requested, properties, true));
            assertTrue(requested.isEmpty());
            assertTrue(properties.isEmpty());
        }

        @ParameterizedTest
        @ValueSource(strings = { "routing", "executor", "ifAbsent" })
        void loadCallbacks_cannotReplaceTheOnlyRequestedProperty(final String callback) throws SQLException {
            final List<String> requested = new ArrayList<>(List.of("created"));
            doAnswer(invocation -> {
                requested.set(0, "details");
                return (Executor) Runnable::run;
            }).when(dao).executor();
            doAnswer(invocation -> {
                requested.set(0, "details");
                return source;
            }).when(dao).dataSource();
            doNothing().when(dao).loadJoinEntities(parent, "created");
            doNothing().when(dao).loadJoinEntities(parent, "details");

            if ("ifAbsent".equals(callback)) {
                doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "created");
                doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "details");

                dao.loadJoinEntitiesIfAbsent(parent, requested, true);

                verify(dao).loadJoinEntitiesIfAbsent(parent, "created");
                verify(dao, never()).loadJoinEntitiesIfAbsent(parent, "details");
                return;
            } else if ("executor".equals(callback)) {
                dao.loadJoinEntities(parent, requested, true);
            } else {
                dao.loadJoinEntities(parent, requested, Runnable::run);
            }

            verify(dao).loadJoinEntities(parent, "created");
            verify(dao, never()).loadJoinEntities(parent, "details");
        }

        @Test
        void parentLookupUsesTheValidatedProjectionWhenRoutingClearsTheCallerList() throws SQLException {
            final Condition condition = mock(Condition.class);
            final List<String> columns = new ArrayList<>(List.of("id"));
            doAnswer(invocation -> {
                columns.clear();
                return source;
            }).when(dao).dataSource();
            doReturn(List.of()).when(dao).list(List.of("id"), condition);

            dao.list(columns, RoutedTask.class, condition);

            assertTrue(columns.isEmpty());
            verify(dao).list(List.of("id"), condition);
        }

        @ParameterizedTest
        @ValueSource(strings = { "class", "classes", "all" })
        void batchGetRetainsRequestedIdsAndColumnsThroughRouting(final String overload) throws SQLException {
            final RoutedParentCrudDao crud = mock(RoutedParentCrudDao.class, CALLS_REAL_METHODS);
            doReturn(RoutedParent.class).when(crud).targetEntityClass();
            doReturn(RoutedParentCrudDao.class).when(crud).targetDaoInterface();
            doReturn("parent").when(crud).targetTableName();
            final List<String> columns = new ArrayList<>(List.of("id"));
            final List<Long> ids = new ArrayList<>(List.of(7L));
            doAnswer(invocation -> {
                columns.clear();
                ids.set(0, 99L);
                return source;
            }).when(crud).dataSource();
            doReturn(List.of()).when(crud).batchGet(List.of(7L), List.of("id"), 3);

            switch (overload) {
                case "class" -> crud.batchGet(ids, columns, RoutedTask.class, 3);
                case "classes" -> crud.batchGet(ids, columns, List.of(RoutedTask.class, RoutedDetails.class), 3);
                default -> crud.batchGet(ids, columns, true, 3);
            }

            assertTrue(columns.isEmpty());
            assertEquals(List.of(99L), ids);
            verify(crud).batchGet(List.of(7L), List.of("id"), 3);
        }

        @ParameterizedTest
        @ValueSource(strings = { "names", "executor", "parallel", "ifAbsent", "all", "allIfAbsent" })
        void loadsRetainTheSameOwnersThroughRoutingAndExecutorLookup(final String overload) throws SQLException {
            final List<RoutedParent> requested = new ArrayList<>(parents);
            doAnswer(invocation -> {
                requested.clear();
                return source;
            }).when(dao).dataSource();
            doAnswer(invocation -> {
                requested.clear();
                return (Executor) Runnable::run;
            }).when(dao).executor();

            switch (overload) {
                case "names" -> dao.loadJoinEntities(Collections.unmodifiableList(requested), names);
                case "executor" -> dao.loadJoinEntities(requested, names, Runnable::run);
                case "parallel" -> dao.loadJoinEntities(requested, names, true);
                case "ifAbsent" -> dao.loadJoinEntitiesIfAbsent(requested, names, Runnable::run);
                case "all" -> dao.loadAllJoinEntities(requested, true);
                default -> dao.loadAllJoinEntitiesIfAbsent(requested, true);
            }

            assertTrue(requested.isEmpty());
            final ArgumentCaptor<Collection<RoutedParent>> owners = ArgumentCaptor.captor();
            verify(dao).loadJoinEntities(owners.capture(), eq("created"), isNull());
            verify(dao).loadJoinEntities(owners.capture(), eq("assigned"), isNull());
            assertSame(parent, owners.getValue().iterator().next());
            assertSame(owners.getAllValues().getFirst(), owners.getValue());
        }

        @Test
        void conditionalLoadCapturesTheProjectionAndPropertiesBeforeMetadataLookup() throws SQLException {
            final List<String> columns = new ArrayList<>(List.of("id"));
            final List<String> requested = new ArrayList<>();
            doAnswer(invocation -> {
                columns.clear();
                requested.clear();
                return RoutedParent.class;
            }).when(dao).targetEntityClass();

            dao.loadJoinEntitiesIfAbsent(parent, "created", columns);
            verify(dao).loadJoinEntities(parent, "created", List.of("id"));
            requested.add("assigned");
            dao.loadJoinEntitiesIfAbsent(parent, requested);
            verify(dao).loadJoinEntities(parent, "assigned", null);
        }

        @Test
        void classLoadersShareOneSnapshotOfTheCurrentBatch() throws SQLException {
            final List<RoutedParent> requested = new ArrayList<>(parents);
            doAnswer(invocation -> {
                requested.clear();
                return null;
            }).when(dao).loadJoinEntities(parents, RoutedTask.class);
            doNothing().when(dao).loadJoinEntities(parents, RoutedDetails.class);

            JoinLoader.loadBatches(dao, requested, List.of(RoutedTask.class, RoutedDetails.class), 3);

            assertTrue(requested.isEmpty());
            final ArgumentCaptor<Collection<RoutedParent>> owners = ArgumentCaptor.captor();
            verify(dao).loadJoinEntities(owners.capture(), eq(RoutedTask.class));
            verify(dao).loadJoinEntities(owners.capture(), eq(RoutedDetails.class));
            assertSame(parent, owners.getValue().iterator().next());
            assertSame(owners.getAllValues().getFirst(), owners.getValue());
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void loadByTypeRetainsBothTheOwnersAndTheRequestedColumns(final boolean ifAbsent) throws SQLException {
            final List<RoutedParent> requested = new ArrayList<>(parents);
            final List<String> columns = new ArrayList<>(List.of("id"));
            doAnswer(invocation -> {
                requested.clear();
                columns.clear();
                return source;
            }).when(dao).dataSource();

            if (ifAbsent) {
                dao.loadJoinEntitiesIfAbsent(requested, RoutedTask.class, columns);
            } else {
                dao.loadJoinEntities(requested, RoutedTask.class, columns);
            }

            assertTrue(requested.isEmpty());
            assertTrue(columns.isEmpty());
            verify(dao).loadJoinEntities(parents, "created", List.of("id"));
            verify(dao).loadJoinEntities(parents, "assigned", List.of("id"));
        }

        @Test
        void deleteOneRelationship_insideTransactionUsesPinnedSourceAndSkipsSubmission() throws SQLException {
            final Connection connection = mock(Connection.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            doReturn(source).when(dao).dataSource();
            doAnswer(invocation -> {
                assertSame(source, DaoUtil.pinnedDataSource(dao));
                return 3;
            }).when(dao).deleteJoinEntities(parents, "assigned");

            final SqlTransaction transaction = JdbcUtil.beginTransaction(source);
            try {
                assertEquals(3, dao.deleteJoinEntities(parents, List.of("assigned", "assigned"), executor));
                assertNull(DaoUtil.pinnedDataSource(dao));
                verifyNoInteractions(executor);
            } finally {
                transaction.rollbackIfNotCommitted();
            }
            verify(connection).rollback();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void deleteWithoutAnInitialRoute_failsWithoutResolvingDataSourceTwice(final boolean batch) throws SQLException {
            // Multi-property executor deletes resolve dataSource() once; if null, fail fast without re-querying.
            doReturn(null, source).when(dao).dataSource();
            if (batch) {
                assertThrows(IllegalStateException.class, () -> dao.deleteJoinEntities(parents, names, executor));
                verify(dao, never()).deleteJoinEntities(parents, "created");
                verify(dao, never()).deleteJoinEntities(parents, "assigned");
            } else {
                assertThrows(IllegalStateException.class, () -> dao.deleteJoinEntities(parent, names, executor));
                verify(dao, never()).deleteJoinEntities(parent, "created");
                verify(dao, never()).deleteJoinEntities(parent, "assigned");
            }
            verify(dao).dataSource();
            verifyNoInteractions(executor);
            assertNull(DaoUtil.pinnedDataSource(dao));
        }

        @Test
        void sequentialLoad_stopsAtSqlFailureAndRespectsTheDaoExceptionContract() throws SQLException {
            final SQLException failure = new SQLException("load failed");
            doThrow(failure).when(dao).loadJoinEntities(parent, "created");
            assertSame(failure, assertThrows(SQLException.class, () -> dao.loadJoinEntities(parent, names, executor)));
            verify(dao, never()).loadJoinEntities(parent, "assigned");

            final RoutedUncheckedParentDao unchecked = mock(RoutedUncheckedParentDao.class, CALLS_REAL_METHODS);
            doReturn(RoutedParent.class).when(unchecked).targetEntityClass();
            doReturn(RoutedUncheckedParentDao.class).when(unchecked).targetDaoInterface();
            doReturn("parent").when(unchecked).targetTableName();
            doAnswer(invocation -> {
                throw failure;
            }).when(unchecked).loadJoinEntities(parent, "created");
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> unchecked.loadJoinEntities(parent, names, executor)).getCause());
            verify(unchecked, never()).loadJoinEntities(parent, "assigned");
            verifyNoInteractions(executor);
        }
    }

    // =========================================================================
    // Null targetEntityClass fallback on loadJoinEntitiesIfAbsent
    // =========================================================================

    interface CheckedRowDao extends Dao<Row, CheckedRowDao>, JoinEntityHelper<Row, CheckedRowDao> {
    }

    interface UncheckedRowDao extends UncheckedDao<Row, UncheckedRowDao>, UncheckedJoinEntityHelper<Row, UncheckedRowDao> {
    }

    public static final class Row {
        private Long id;
        private Object children;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Object getChildren() {
            return children;
        }

        public void setChildren(final Object children) {
            this.children = children;
        }
    }

    @Nested
    class NullTargetEntityClassTests {

        private JoinEntityHelper<Row, ?> rowDao(final boolean unchecked, final Class<Row> targetEntityClass) {
            final JoinEntityHelper<Row, ?> dao = unchecked ? mock(UncheckedRowDao.class, CALLS_REAL_METHODS) : mock(CheckedRowDao.class, CALLS_REAL_METHODS);
            doReturn(targetEntityClass).when(dao).targetEntityClass();
            return dao;
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void noEntitiesAndNoTargetEntityClassChecksOnlyThatNamesAreNotEmpty(final boolean unchecked) throws Exception {
            final JoinEntityHelper<Row, ?> dao = rowDao(unchecked, null);
            final Executor executor = Runnable::run;

            dao.loadJoinEntitiesIfAbsent(List.of(), List.of("children", "unknown"));
            dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, List.of("unknown"));
            dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown"), executor);
            dao.loadJoinEntitiesIfAbsent(List.of(), "unknown");
            dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, "unknown", List.of("id"));

            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), Arrays.asList("children", null)));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("")));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of(""), executor));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), ""));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, (String) null));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void entitiesWithoutTargetEntityClassResolveNamesAgainstTheEntityClass(final boolean unchecked) throws Exception {
            final JoinEntityHelper<Row, ?> dao = rowDao(unchecked, null);
            final Row loaded = new Row();
            loaded.setChildren(List.of());

            dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("children"));
            dao.loadJoinEntitiesIfAbsent(List.of(loaded), "children");

            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("unknown")));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), "unknown"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void noEntitiesWithTargetEntityClassRejectsUnknownNames(final boolean unchecked) throws Exception {
            final JoinEntityHelper<Row, ?> dao = rowDao(unchecked, Row.class);

            dao.loadJoinEntitiesIfAbsent(List.of(), List.of("children"));
            dao.loadJoinEntitiesIfAbsent(List.of(), "children");

            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown")));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), "unknown"));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown"), Runnable::run));
        }
    }

    // =========================================================================
    // Enum key binding alias checks (H2 integration + DaoUtil probes)
    // =========================================================================

    public enum Level {
        LOW, MEDIUM, HIGH
    }

    public enum Coded {
        RED(10), GREEN(20);

        private final int code;

        Coded(final int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    public enum Labeled {
        ONE("one"), TWO("two");

        private final String label;

        Labeled(final String label) {
            this.label = label;
        }

        @JsonXmlValue
        public String label() {
            return label;
        }

        @JsonXmlCreator
        public static Labeled of(final String label) {
            for (final Labeled value : values()) {
                if (value.label.equals(label)) {
                    return value;
                }
            }
            throw new IllegalArgumentException(label);
        }
    }

    // Counts how often the binding reads the JSON value; used by one test only so no other test warms its cache entry.
    public enum CountedLabel {
        FIRST, SECOND;

        static final AtomicInteger READS = new AtomicInteger();

        @JsonXmlValue
        public int number() {
            READS.incrementAndGet();
            return ordinal() + 100;
        }

        @JsonXmlCreator
        public static CountedLabel of(final int number) {
            return values()[number - 100];
        }
    }

    public static class Counted {
        @Type(enumerated = EnumType.ORDINAL)
        public CountedLabel label;
    }

    public static class Bindings {
        public Level byName;
        @Type(enumerated = EnumType.ORDINAL)
        public Level byOrdinal;
        @Type(enumerated = EnumType.CODE)
        public Coded byCode;
        @Type(enumerated = EnumType.ORDINAL)
        public Labeled byJsonValue;
        public Long number;
        public String text;
    }

    @Table("ek_ordinal")
    public static class OrdinalRow {
        @Id
        @Type(enumerated = EnumType.ORDINAL)
        public Level id;
        public String name;

        public OrdinalRow() {
        }

        OrdinalRow(final Level id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    @Table("ek_named")
    public static class NamedRow {
        @Id
        public Level id;
        public String name;

        public NamedRow() {
        }

        NamedRow(final Level id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public interface OrdinalRowDao extends CrudDao<OrdinalRow, Level, OrdinalRowDao> {
    }

    public interface NamedRowDao extends CrudDao<NamedRow, Level, NamedRowDao> {
    }

    @Nested
    @Tag("integration")
    class EnumKeyBindingAliasCheckTests {
        private Connection keeper;
        private JdbcDataSource ds;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:enum_key_binding_alias_check_" + UUID.randomUUID());
            keeper = ds.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE ek_ordinal(id INT PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO ek_ordinal VALUES(0, 'low')");
                stmt.execute("CREATE TABLE ek_named(id VARCHAR(10) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO ek_named VALUES('LOW', 'low')");
            }
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }

        private PropInfo prop(final String name) {
            return ParserUtil.getBeanInfo(Bindings.class).getPropInfo(name);
        }

        @Test
        void onlyEnumsBoundAsDistinctIntegersAreExactKeys() {
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("byName")));
            assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("byName")));
            assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("byOrdinal")));
            assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("byOrdinal")));
            assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("byCode")));
            assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("byCode")));
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("byJsonValue")));
            assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("byJsonValue")));

            assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("number")));
            assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("number")));
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("text")));
            assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("text")));
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(null));
            assertTrue(DaoUtil.mayMatchOutsideHintFor(null));

            assertTrue(DaoUtil.mayHaveKeyAliases(Level.class));
        }

        @Test
        void theBindingIsProbedOncePerEnumClassAndRepresentation() {
            final PropInfo label = ParserUtil.getBeanInfo(Counted.class).getPropInfo("label");
            final int before = CountedLabel.READS.get();

            assertFalse(DaoUtil.mayHaveKeyAliasesFor(label));
            final int probed = CountedLabel.READS.get();
            assertEquals(CountedLabel.values().length, probed - before);

            assertFalse(DaoUtil.mayHaveKeyAliasesFor(label));
            assertFalse(DaoUtil.mayMatchOutsideHintFor(label));
            assertEquals(probed, CountedLabel.READS.get());
        }

        @Test
        void batchRefreshSkipsTheMissVerificationForOrdinalKeys() throws SQLException {
            final OrdinalRowDao dao = JdbcUtil.createDao(OrdinalRowDao.class, ds);
            final List<OrdinalRow> rows = List.of(new OrdinalRow(Level.LOW, "stale"), new OrdinalRow(Level.MEDIUM, "stale"),
                    new OrdinalRow(Level.HIGH, "stale"));

            startCounting();
            assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
            assertEquals(List.of("low", "stale", "stale"), rows.stream().map(row -> row.name).toList());
            assertEquals(1L, selectCount("EK_ORDINAL"));
        }

        @Test
        void batchRefreshStillVerifiesMissesForNameBoundKeys() throws SQLException {
            final NamedRowDao dao = JdbcUtil.createDao(NamedRowDao.class, ds);
            final List<NamedRow> rows = List.of(new NamedRow(Level.LOW, "stale"), new NamedRow(Level.MEDIUM, "stale"), new NamedRow(Level.HIGH, "stale"));

            startCounting();
            assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
            assertEquals(List.of("low", "stale", "stale"), rows.stream().map(row -> row.name).toList());
            assertEquals(2L, selectCount("EK_NAMED"));
        }

        @Test
        void batchUpsertSkipsTheInsertExistenceCheckForOrdinalKeys() throws SQLException {
            final OrdinalRowDao dao = JdbcUtil.createDao(OrdinalRowDao.class, ds);

            startCounting();
            dao.batchUpsert(List.of(new OrdinalRow(Level.LOW, "updated"), new OrdinalRow(Level.MEDIUM, "new"), new OrdinalRow(Level.HIGH, "new")));
            assertEquals(1L, selectCount("EK_ORDINAL"));

            assertEquals("updated", dao.get(Level.LOW).orElseThrow().name);
            assertEquals("new", dao.get(Level.MEDIUM).orElseThrow().name);
            assertEquals("new", dao.get(Level.HIGH).orElseThrow().name);
        }

        @Test
        void batchUpsertStillChecksInsertsForNameBoundKeys() throws SQLException {
            final NamedRowDao dao = JdbcUtil.createDao(NamedRowDao.class, ds);

            startCounting();
            dao.batchUpsert(List.of(new NamedRow(Level.LOW, "updated"), new NamedRow(Level.MEDIUM, "new"), new NamedRow(Level.HIGH, "new")));
            assertEquals(2L, selectCount("EK_NAMED"));

            assertEquals("updated", dao.get(Level.LOW).orElseThrow().name);
            assertEquals("new", dao.get(Level.MEDIUM).orElseThrow().name);
            assertEquals("new", dao.get(Level.HIGH).orElseThrow().name);
        }

        private void startCounting() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SET QUERY_STATISTICS TRUE");
            }
        }

        private long selectCount(final String table) throws SQLException {
            try (Statement stmt = keeper.createStatement();
                 ResultSet stats = stmt
                         .executeQuery("SELECT COALESCE(SUM(execution_count), 0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS WHERE sql_statement ILIKE 'SELECT%"
                                 + table + "%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
                assertTrue(stats.next());
                return stats.getLong(1);
            }
        }
    }

    // =========================================================================
    // Long (>128 char) column-name spellings & source-join column-map fallback
    // =========================================================================

    static final String LONG_COL_TAIL = "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx";
    static final String MIXED_COLUMN = "LongColumnName" + LONG_COL_TAIL;
    static final String LOWER_COLUMN = "longcolumnname" + LONG_COL_TAIL;
    static final String OTHER_MIXED_SPELLING = "lONGcOLUMNnAME" + LONG_COL_TAIL;
    static final String FALLBACK_LONG_COLUMN = "longcolumnname"
            + "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx";

    @Data
    @Table("lmc_src_mixed")
    public static class SrcMixed {
        @Id
        @Column(MIXED_COLUMN)
        private Long userId;
        private String name;
        @JoinedBy("userId=ownerId")
        private List<ChildMixed> items;
        @JoinedBy("userId=LmcLinkMixed.srcId, LmcLinkMixed.tagId=tagKey")
        private List<TagMixed> tags;
    }

    @Data
    @Table("lmc_child_mixed")
    public static class ChildMixed {
        @Id
        private Long id;
        @Column(MIXED_COLUMN)
        private Long ownerId;
        private String name;
    }

    @Data
    @Table("lmc_tag_mixed")
    public static class TagMixed {
        @Id
        @Column(MIXED_COLUMN)
        private Long tagKey;
        private String name;
    }

    @Data
    @Table("lmc_src_lower")
    public static class SrcLower {
        @Id
        @Column(LOWER_COLUMN)
        private Long userId;
        private String name;
        @JoinedBy("userId=ownerId")
        private List<ChildLower> items;
        @JoinedBy("userId=LmcLinkLower.srcId, LmcLinkLower.tagId=tagKey")
        private List<TagLower> tags;
    }

    @Data
    @Table("lmc_child_lower")
    public static class ChildLower {
        @Id
        private Long id;
        @Column(LOWER_COLUMN)
        private Long ownerId;
        private String name;
    }

    @Data
    @Table("lmc_tag_lower")
    public static class TagLower {
        @Id
        @Column(LOWER_COLUMN)
        private Long tagKey;
        private String name;
    }

    @Data
    @Table("lmc_src_shadow")
    public static class SrcShadow {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private List<ChildShadow> items;
    }

    @Data
    @Table("lmc_child_shadow")
    public static class ChildShadow {
        @Id
        private Long id;
        @Column("owner")
        private Long ownerId;
        @Column("owner_name")
        private String owner;
    }

    public interface SrcMixedDao extends UncheckedCrudDao<SrcMixed, Long, SrcMixedDao>, UncheckedCrudJoinEntityHelper<SrcMixed, Long, SrcMixedDao> {
    }

    public interface ChildMixedDao extends UncheckedCrudDao<ChildMixed, Long, ChildMixedDao> {
    }

    public interface TagMixedDao extends UncheckedCrudDao<TagMixed, Long, TagMixedDao> {
    }

    public interface SrcLowerDao extends UncheckedCrudDao<SrcLower, Long, SrcLowerDao>, UncheckedCrudJoinEntityHelper<SrcLower, Long, SrcLowerDao> {
    }

    public interface ChildLowerDao extends UncheckedCrudDao<ChildLower, Long, ChildLowerDao> {
    }

    public interface TagLowerDao extends UncheckedCrudDao<TagLower, Long, TagLowerDao> {
    }

    public interface SrcShadowDao extends UncheckedCrudDao<SrcShadow, Long, SrcShadowDao>, UncheckedCrudJoinEntityHelper<SrcShadow, Long, SrcShadowDao> {
    }

    public static final class LongColumnJoinSource {
        @Id
        @Column(FALLBACK_LONG_COLUMN)
        private Long userId;
        private String name;
        @JoinedBy("userId=ownerId")
        private List<LongColumnJoinChild> items;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public List<LongColumnJoinChild> getItems() {
            return items;
        }

        public void setItems(final List<LongColumnJoinChild> items) {
            this.items = items;
        }
    }

    public static final class LongColumnJoinChild {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    interface LongColumnJoinDao extends Dao<LongColumnJoinSource, LongColumnJoinDao>, JoinEntityHelper<LongColumnJoinSource, LongColumnJoinDao> {
    }

    interface LongColumnCrudDao extends CrudDao<LongColumnJoinSource, Long, LongColumnCrudDao> {
    }

    @Nested
    class LongColumnSpellingAndFallbackTests {

        private Map<String, String> spellings(final boolean mixedDeclaration) {
            final Map<String, String> result = new LinkedHashMap<>();
            result.put("as declared", mixedDeclaration ? MIXED_COLUMN : LOWER_COLUMN);
            result.put("lower case", LOWER_COLUMN);
            result.put("upper case", MIXED_COLUMN.toUpperCase(Locale.ROOT));
            result.put("declared mixed case", MIXED_COLUMN);
            result.put("other mixed case", OTHER_MIXED_SPELLING);
            return result;
        }

        private List<String> selectColumns(final String sql) {
            return Arrays.asList(sql.substring("SELECT ".length(), sql.indexOf(" FROM ")).split(", "));
        }

        private String shorten(final Object value) {
            return String.valueOf(value).replace(LONG_COL_TAIL, "~").replace(LONG_COL_TAIL.toUpperCase(Locale.ROOT), "~");
        }

        private Class<?> srcClass(final boolean mixed) {
            return mixed ? SrcMixed.class : SrcLower.class;
        }

        private Class<?> srcDaoClass(final boolean mixed) {
            return mixed ? SrcMixedDao.class : SrcLowerDao.class;
        }

        private String srcTable(final boolean mixed) {
            return mixed ? "lmc_src_mixed" : "lmc_src_lower";
        }

        private Class<?> childClass(final boolean mixed) {
            return mixed ? ChildMixed.class : ChildLower.class;
        }

        private void assertSelectsKeyOnce(final String sql, final int expectedColumnCount, final String keyPropName, final String message) {
            final List<String> columns = selectColumns(sql);
            assertEquals(expectedColumnCount, columns.size(), message);
            assertTrue(columns.stream().noneMatch(it -> it.endsWith(" AS \"" + keyPropName + "\"")), message);
        }

        private long userId(final Object source) {
            return Beans.<Long> getPropValue(source, "userId");
        }

        private DataSource recordingPreparedSql(final DataSource ds, final List<String> executed) {
            final ClassLoader loader = JoinEntityHelperTest.class.getClassLoader();
            return (DataSource) Proxy.newProxyInstance(loader, new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
                final Object result = invokeUnwrapped(ds, method, args);
                if (result instanceof Connection) {
                    return Proxy.newProxyInstance(loader, new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                        if ("prepareStatement".equals(connMethod.getName())) {
                            executed.add((String) connArgs[0]);
                        }
                        return invokeUnwrapped(result, connMethod, connArgs);
                    });
                }
                return result;
            });
        }

        private Object invokeUnwrapped(final Object target, final Method method, final Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }

        @Test
        void precondition_beanMetadataDoesNotResolveOtherCaseVariants() {
            for (final Class<?> cls : List.of(SrcMixed.class, ChildMixed.class, TagMixed.class, SrcLower.class, ChildLower.class, TagLower.class)) {
                assertNull(ParserUtil.getBeanInfo(cls).getPropInfo(OTHER_MIXED_SPELLING), cls.getSimpleName());
            }

            assertNull(ParserUtil.getBeanInfo(ChildLower.class).getPropInfo(MIXED_COLUMN));
            assertNotNull(ParserUtil.getBeanInfo(ChildMixed.class).getPropInfo(MIXED_COLUMN));
        }

        @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
        @Test
        void sourceSide_keySelectedUnderColumnSpelling_selectionUnchanged() {
            for (final boolean mixed : new boolean[] { true, false }) {
                final JoinEntityHelper dao = mock(JoinEntityHelper.class);
                when(dao.targetDaoInterface()).thenReturn((Class) srcDaoClass(mixed));
                when(dao.targetEntityClass()).thenReturn(srcClass(mixed));
                when(dao.targetTableName()).thenReturn(srcTable(mixed));

                for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                    final String message = (mixed ? "mixed" : "lower") + " declaration, selected " + spelling.getKey();
                    final List<String> selection = List.of(spelling.getValue(), "name");

                    assertSame(selection, DaoUtil.includeSourceJoinPropNames(dao, selection, childClass(mixed)), message);
                    assertSame(selection, DaoUtil.includeSourceJoinPropNames(dao, selection, List.<Class<?>> of(childClass(mixed))), message);
                    assertSame(selection, DaoUtil.includeAllSourceJoinPropNames(dao, selection), message);
                }

                assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), childClass(mixed)));
            }
        }

        @SuppressWarnings("deprecation")
        @Test
        void batchGetRecognizesSelectedIdAcrossChunksWhenOnlyColumnMapResolvesIt() throws SQLException {
            final String mixedCaseColumn = "Long" + FALLBACK_LONG_COLUMN.substring(4);
            final List<String> selected = List.of(mixedCaseColumn, "name");
            final LongColumnCrudDao dao = mock(LongColumnCrudDao.class, CALLS_REAL_METHODS);
            when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
            final LongColumnJoinSource row = new LongColumnJoinSource();
            row.setUserId(1L);
            when(dao.list(eq(selected), ArgumentMatchers.any(Condition.class))).thenReturn(List.of(row));

            assertEquals(List.of(row), dao.batchGet(List.of(1L, 2L), selected, 1));
            verify(dao, Mockito.times(2)).list(eq(selected), ArgumentMatchers.any(Condition.class));
        }

        @SuppressWarnings("deprecation")
        @Test
        void batchGetKeepsRowsFromEveryChunkWhenExpressionResemblesId() throws SQLException {
            final List<String> selected = List.of("user - id", "name");
            final LongColumnCrudDao dao = mock(LongColumnCrudDao.class, CALLS_REAL_METHODS);
            when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
            final LongColumnJoinSource first = new LongColumnJoinSource();
            final LongColumnJoinSource second = new LongColumnJoinSource();
            when(dao.list(eq(selected), ArgumentMatchers.any(Condition.class))).thenReturn(List.of(first)).thenReturn(List.of(second));

            assertEquals(List.of(first, second), dao.batchGet(List.of(1L, 2L), selected, 1));
            verify(dao, Mockito.times(2)).list(eq(selected), ArgumentMatchers.any(Condition.class));
        }

        @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
        @Test
        void includeSourceJoinPropNames_columnSpellingUnresolvedByBeanMetadataAndExpression() {
            final String mixedCaseColumn = "Long" + FALLBACK_LONG_COLUMN.substring(4);
            assertNull(ParserUtil.getBeanInfo(LongColumnJoinSource.class).getPropInfo(mixedCaseColumn));

            final LongColumnJoinDao dao = mock(LongColumnJoinDao.class);
            when(dao.targetDaoInterface()).thenReturn((Class) LongColumnJoinDao.class);
            when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
            when(dao.targetTableName()).thenReturn("long_column_join_source");

            final List<String> alreadySelected = List.of(mixedCaseColumn, "name");
            assertSame(alreadySelected, DaoUtil.includeSourceJoinPropNames(dao, alreadySelected, LongColumnJoinChild.class));
            assertSame(alreadySelected, DaoUtil.includeAllSourceJoinPropNames(dao, alreadySelected));

            final List<String> missingKey = List.of("name");
            assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, missingKey, LongColumnJoinChild.class));

            final List<String> expression = List.of("user - id");
            assertEquals(List.of("user - id", "userId"), DaoUtil.includeSourceJoinPropNames(dao, expression, LongColumnJoinChild.class));
            assertEquals(List.of("user - id", "userId"), DaoUtil.includeAllSourceJoinPropNames(dao, expression));
        }

        @Test
        void referencedSide_keySelectedUnderColumnSpelling_notAddedAgain() {
            for (final Dsl dsl : List.of(PSC, Dsl.PAC, PLC)) {
                for (final boolean mixed : new boolean[] { true, false }) {
                    final JoinInfo items = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "items");
                    final JoinInfo tags = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "tags");

                    for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                        final String message = (mixed ? "mixed" : "lower") + " declaration, selected " + spelling.getKey() + ": ";
                        final List<String> selection = List.of(spelling.getValue(), "name");

                        for (final int batchSize : new int[] { 1, 2 }) {
                            final String oneToMany = items.batchSelectSqlPlan(dsl)._1.apply(selection, batchSize);
                            assertSelectsKeyOnce(oneToMany, 2, "ownerId", message + shorten(oneToMany));

                            final String manyToMany = tags.batchSelectSqlPlan(dsl)._1.apply(selection, batchSize);
                            assertSelectsKeyOnce(manyToMany, 3, "tagKey", message + shorten(manyToMany));
                        }

                        final String manyToManySingle = tags.selectSqlPlan(dsl)._1.apply(selection);
                        assertSelectsKeyOnce(manyToManySingle, 2, "tagKey", message + shorten(manyToManySingle));
                    }
                }
            }
        }

        @Test
        void referencedSide_keyNotSelected_added() {
            for (final boolean mixed : new boolean[] { true, false }) {
                final String column = mixed ? MIXED_COLUMN : LOWER_COLUMN;
                final JoinInfo items = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "items");
                final JoinInfo tags = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "tags");

                for (final int batchSize : new int[] { 1, 2 }) {
                    assertEquals(List.of(column + " AS \"ownerId\"", "name AS \"name\""),
                            selectColumns(items.batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize)));
                    assertEquals(3, selectColumns(tags.batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize)).size());
                }

                assertEquals(List.of(column + " AS \"tagKey\"", "name AS \"name\""), selectColumns(tags.selectSqlPlan(PSC)._1.apply(List.of("name"))));
            }
        }

        @Test
        void referencedSide_keyColumnNameThatIsAnotherProperty_keyStillAdded() {
            final JoinInfo items = JoinInfo.getPropJoinInfo(SrcShadowDao.class, SrcShadow.class, "lmc_src_shadow", "items");

            for (final int batchSize : new int[] { 1, 2 }) {
                final String sql = items.batchSelectSqlPlan(PSC)._1.apply(List.of("owner"), batchSize);
                assertEquals(List.of("owner AS \"ownerId\"", "owner_name AS \"owner\""), selectColumns(sql), sql);
            }
        }

        @Tag("integration")
        @SuppressWarnings({ "rawtypes", "unchecked" })
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void load_keySelectedUnderColumnSpelling_selectedOnceAndEntitiesMatched(final boolean camelCase) throws Exception {
            final Dsl dsl = camelCase ? PLC : PSC;
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:join_key_long_column_" + System.nanoTime());
            try (Connection conn = h2.getConnection()) {
                try (Statement stmt = conn.createStatement()) {
                    for (final boolean mixed : new boolean[] { true, false }) {
                        final String suffix = mixed ? "mixed" : "lower";
                        final String column = mixed ? MIXED_COLUMN : LOWER_COLUMN;

                        stmt.execute("CREATE TABLE lmc_src_" + suffix + " (" + column + " BIGINT PRIMARY KEY, name VARCHAR(32))");
                        stmt.execute("CREATE TABLE lmc_child_" + suffix + " (id BIGINT PRIMARY KEY, " + column + " BIGINT, name VARCHAR(32))");
                        stmt.execute("CREATE TABLE lmc_tag_" + suffix + " (" + column + " BIGINT PRIMARY KEY, name VARCHAR(32))");
                        stmt.execute("CREATE TABLE lmc_link_" + suffix + (camelCase ? " (srcId BIGINT, tagId BIGINT)" : " (src_id BIGINT, tag_id BIGINT)"));

                        for (int i = 1; i <= 3; i++) {
                            stmt.execute("INSERT INTO lmc_src_" + suffix + " VALUES (" + i + ", 's" + i + "')");
                            stmt.execute("INSERT INTO lmc_tag_" + suffix + " VALUES (" + (i * 100) + ", 't" + i + "')");
                            stmt.execute("INSERT INTO lmc_child_" + suffix + " VALUES (" + (i * 10) + ", " + i + ", 'c" + i + "a')");
                            stmt.execute("INSERT INTO lmc_child_" + suffix + " VALUES (" + (i * 10 + 1) + ", " + i + ", 'c" + i + "b')");
                            stmt.execute("INSERT INTO lmc_link_" + suffix + " VALUES (" + i + ", " + (i * 100) + ")");
                        }
                    }
                }

                final List<String> executed = new CopyOnWriteArrayList<>();
                final DataSource ds = recordingPreparedSql(h2, executed);

                for (final boolean mixed : new boolean[] { true, false }) {
                    final UncheckedCrudJoinEntityHelper dao = (UncheckedCrudJoinEntityHelper) JdbcUtil.createDao((Class) srcDaoClass(mixed), ds,
                            dsl.sqlDialect());
                    JdbcUtil.createDao((Class) (mixed ? ChildMixedDao.class : ChildLowerDao.class), ds, dsl.sqlDialect());
                    JdbcUtil.createDao((Class) (mixed ? TagMixedDao.class : TagLowerDao.class), ds, dsl.sqlDialect());

                    for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                        final String message = (camelCase ? "camel case, " : "snake case, ") + (mixed ? "mixed" : "lower") + " declaration, selected "
                                + spelling.getKey() + ": ";
                        final List<String> selection = List.of(spelling.getValue(), "name");

                        for (final boolean batch : new boolean[] { true, false }) {
                            final List<Object> sources = new ArrayList<>(((UncheckedCrudDao) dao).list(Filters.alwaysTrue()));
                            sources.sort((x, y) -> Long.compare(userId(x), userId(y)));
                            assertEquals(3, sources.size());

                            final List<Object> loaded = batch ? sources : sources.subList(0, 1);

                            executed.clear();
                            if (batch) {
                                dao.loadJoinEntities(loaded, "items", selection);
                            } else {
                                dao.loadJoinEntities(loaded.get(0), "items", selection);
                            }

                            assertEquals(1, executed.size(), message);
                            assertEquals(2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));

                            for (final Object source : loaded) {
                                final long id = userId(source);
                                final List<Object> items = Beans.getPropValue(source, "items");
                                final List<String> names = new ArrayList<>();
                                for (final Object item : items) {
                                    assertEquals((Long) id, Beans.getPropValue(item, "ownerId"), message);
                                    names.add(Beans.getPropValue(item, "name"));
                                }
                                names.sort(null);
                                assertEquals(List.of("c" + id + "a", "c" + id + "b"), names, message);
                            }

                            executed.clear();
                            if (batch) {
                                dao.loadJoinEntities(loaded, "tags", selection);
                            } else {
                                dao.loadJoinEntities(loaded.get(0), "tags", selection);
                            }

                            assertEquals(1, executed.size(), message);
                            assertEquals(batch ? 3 : 2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));

                            for (final Object source : loaded) {
                                final long id = userId(source);
                                final List<Object> tags = Beans.getPropValue(source, "tags");
                                assertEquals(1, tags.size(), message);
                                assertEquals((Long) (id * 100), Beans.getPropValue(tags.get(0), "tagKey"), message);
                                assertEquals("t" + id, Beans.getPropValue(tags.get(0), "name"), message);
                            }
                        }

                        executed.clear();
                        final List<Object> sources = new ArrayList<>(
                                ((UncheckedJoinEntityHelper) dao).list(selection, childClass(mixed), Filters.alwaysTrue()));

                        assertEquals(2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));
                        assertEquals(3, sources.size(), message);

                        for (final Object source : sources) {
                            final long id = userId(source);
                            final List<Object> items = Beans.getPropValue(source, "items");
                            assertEquals("s" + id, Beans.getPropValue(source, "name"), message);
                            assertEquals(2, items.size(), message);
                            for (final Object item : items) {
                                assertEquals((Long) id, Beans.getPropValue(item, "ownerId"), message);
                            }
                        }
                    }
                }
            }
        }

        @Tag("integration")
        @Test
        void explicitWriteTargetsResolveLongColumnSpellingsBeforeValidationAndBinding() throws Exception {
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:long_column_target_" + System.nanoTime());
            try (Connection conn = h2.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE lmc_child_mixed(id BIGINT PRIMARY KEY, " + MIXED_COLUMN + " BIGINT UNIQUE, name VARCHAR(32))");
                final ChildMixedDao children = JdbcUtil.createDao(ChildMixedDao.class, h2);
                final ChildMixed item = new ChildMixed();
                item.setId(1L);
                item.setOwnerId(10L);
                final List<String> owner = List.of(OTHER_MIXED_SPELLING);
                children.insert(item, List.of("id", OTHER_MIXED_SPELLING));
                assertEquals(10L, children.getOrNull(1L).getOwnerId());
                item.setOwnerId(11L);
                assertEquals(1, children.update(item, owner));
                assertEquals(11L, children.getOrNull(1L).getOwnerId());
                assertEquals(1, children.update(OTHER_MIXED_SPELLING, 12L, 1L));
                assertEquals(12L, children.getOrNull(1L).getOwnerId());
                assertEquals(1, children.update(Map.of(OTHER_MIXED_SPELLING, 13L), Filters.eq("id", 1L)));
                assertEquals(13L, children.getOrNull(1L).getOwnerId());

                assertThrows(IllegalArgumentException.class, () -> children.update(Map.of("ownerId", 14L, OTHER_MIXED_SPELLING, 15L), 1L));
                assertThrows(IllegalArgumentException.class, () -> children.batchUpdate(List.of(), List.of("ownerId", OTHER_MIXED_SPELLING)));
                assertEquals(13L, children.getOrNull(1L).getOwnerId());
            }
        }

        @Tag("integration")
        @Test
        void refreshAndUpsertAcceptTheSameColumnSpellingsAsRead() throws Exception {
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:long_column_write_" + System.nanoTime());
            try (Connection conn = h2.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE lmc_child_mixed(id BIGINT PRIMARY KEY, " + MIXED_COLUMN + " BIGINT UNIQUE, name VARCHAR(32))");
                stmt.execute("INSERT INTO lmc_child_mixed VALUES(1, 41, 'stored')");
                final ChildMixedDao children = JdbcUtil.createDao(ChildMixedDao.class, h2);
                final ChildMixed item = children.getOrNull(1L, List.of("id", OTHER_MIXED_SPELLING));
                assertEquals(41L, item.getOwnerId());
                item.setOwnerId(null);
                assertTrue(children.refresh(item, List.of(OTHER_MIXED_SPELLING)));
                assertEquals(41L, item.getOwnerId());
                item.setOwnerId(null);
                assertEquals(1, children.batchRefresh(List.of(item), List.of(OTHER_MIXED_SPELLING, "ownerId")));
                assertEquals(41L, item.getOwnerId());
                item.setId(null);
                item.setName("single");
                assertEquals(1L, children.upsert(item, List.of(OTHER_MIXED_SPELLING)).getId());
                assertEquals("single", children.getOrNull(1L).getName());
                item.setName("batch");
                assertEquals(1L, children.batchUpsert(List.of(item), List.of(OTHER_MIXED_SPELLING, "ownerId")).getFirst().getId());
                assertEquals("batch", children.getOrNull(1L).getName());

                final SrcMixedDao sources = JdbcUtil.createDao(SrcMixedDao.class, h2);
                assertThrows(IllegalArgumentException.class, () -> sources.batchUpsert(List.of(), List.of("items")));
                assertThrows(IllegalArgumentException.class, () -> sources.upsert(new SrcMixed(), List.of("tags")));
            }
        }
    }

}

@Data
@Table("lmc_link_mixed")
final class LmcLinkMixed {
    private Long srcId;
    private Long tagId;
}

@Data
@Table("lmc_link_lower")
final class LmcLinkLower {
    private Long srcId;
    private Long tagId;
}
