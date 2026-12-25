package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

import lombok.Data;

public class UncheckedJoinEntityHelperTest extends TestBase {

    interface TestUncheckedJoinDao extends UncheckedDao<TestEntity, TestUncheckedJoinDao>, UncheckedJoinEntityHelper<TestEntity, TestUncheckedJoinDao> {
    }

    static final class TestEntity {
        private long id;

        private String orders;

        private String addresses;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getOrders() {
            return orders;
        }

        public void setOrders(String orders) {
            this.orders = orders;
        }

        public String getAddresses() {
            return addresses;
        }

        public void setAddresses(String addresses) {
            this.addresses = addresses;
        }
    }

    @SuppressWarnings("deprecation")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void deleteOverloads_parallelFlagSelectsTheDefaultExecutorOnlyWhenRequested(final boolean parallel) {
        final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final Executor executor = Runnable::run;
        final TestEntity entity = new TestEntity();
        final List<TestEntity> batch = List.of(entity);
        final List<String> names = List.of("orders");
        doReturn(executor).when(dao).executor();
        doReturn(1).when(dao).deleteJoinEntities(entity, names);
        doReturn(2).when(dao).deleteJoinEntities(batch, names);
        doReturn(3).when(dao).deleteAllJoinEntities(entity);
        doReturn(4).when(dao).deleteAllJoinEntities(batch);
        doReturn(5).when(dao).deleteJoinEntities(entity, names, executor);
        doReturn(6).when(dao).deleteJoinEntities(batch, names, executor);
        doReturn(7).when(dao).deleteAllJoinEntities(entity, executor);
        doReturn(8).when(dao).deleteAllJoinEntities(batch, executor);

        assertEquals(parallel ? 5 : 1, dao.deleteJoinEntities(entity, names, parallel));
        assertEquals(parallel ? 6 : 2, dao.deleteJoinEntities(batch, names, parallel));
        assertEquals(parallel ? 7 : 3, dao.deleteAllJoinEntities(entity, parallel));
        assertEquals(parallel ? 8 : 4, dao.deleteAllJoinEntities(batch, parallel));
        verify(dao, Mockito.times(parallel ? 4 : 0)).executor();
    }

    @Test
    public void testFindFirst_LoadsRequestedJoinEntity() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findFirst(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        Optional<TestEntity> result = dao.findFirst(null, String.class, condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testFindFirst_LoadsAllJoinEntitiesWhenRequested() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testFindFirst_LoadsEachRequestedJoinEntity_CollectionOfClasses() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    @Test
    public void testFindOnlyOne_LoadsEachRequestedJoinEntity() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    @Test
    public void testFindOnlyOne_LoadsSingleJoinEntityClass() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne(null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class));

        Optional<TestEntity> result = dao.findOnlyOne(null, String.class, condition);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testFindOnlyOne_LoadsAllJoinEntitiesWhenRequested() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.findOnlyOne((Collection<String>) null, condition)).thenReturn(Optional.of(entity));
        doNothing().when(dao).loadAllJoinEntities(entity);

        Optional<TestEntity> result = dao.findOnlyOne(null, true, condition);

        assertTrue(result.isPresent());
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testList_LoadsSingleJoinEntityClass() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    @Test
    public void testList_LoadsCollectionOfJoinEntityClasses() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    @Test
    public void testList_LoadsAllJoinEntitiesWhenRequested() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);
        List<TestEntity> entities = List.of(entity);

        when(dao.list((Collection<String>) null, condition)).thenReturn(entities);
        doNothing().when(dao).loadAllJoinEntities(entities);

        List<TestEntity> result = dao.list(null, true, condition);

        assertNotNull(result);
        verify(dao).loadAllJoinEntities(entities);
    }

    @Test
    public void testLoadJoinEntities_SingleEntity_ClassOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntities(eq(entity), eq(String.class), isNull());

        dao.loadJoinEntities(entity, String.class);

        verify(dao).loadJoinEntities(entity, String.class, null);
    }

    @Test
    public void testLoadJoinEntities_CollectionEntity_ClassOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntities(eq(entities), eq(String.class), isNull());

        dao.loadJoinEntities(entities, String.class);

        verify(dao).loadJoinEntities(entities, String.class, null);
    }

    @Test
    public void testLoadJoinEntities_SingleEntity_PropNameOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntities(eq(entity), eq("orders"), isNull());

        dao.loadJoinEntities(entity, "orders");

        verify(dao).loadJoinEntities(entity, "orders", null);
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_SingleEntity_ClassOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), eq(String.class), isNull());

        dao.loadJoinEntitiesIfAbsent(entity, String.class);

        verify(dao).loadJoinEntitiesIfAbsent(entity, String.class, null);
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_ClassOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entities), eq(String.class), isNull());

        dao.loadJoinEntitiesIfAbsent(entities, String.class);

        verify(dao).loadJoinEntitiesIfAbsent(entities, String.class, null);
    }

    // loadJoinEntities(entity, Collection<String>) — loops over each property name.
    @Test
    public void testLoadJoinEntities_Entity_PropNames_LoopsEach() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders", "addresses"));

            verify(dao).loadJoinEntities(entity, "orders");
            verify(dao).loadJoinEntities(entity, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntities(entity, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        dao.loadJoinEntities(entity, List.of("orders"), false);

        verify(dao).loadJoinEntities(entity, List.of("orders"));
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_WithExecutor_RunsLoad() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entity, "orders");
            verify(dao).loadJoinEntities(entity, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_WithExecutor_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntities(entity, List.<String> of(), Runnable::run);
        Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyString());
    }

    @Test
    public void testLoadJoinEntities_Entity_PropNames_InParallelTrue_UsesExecutor() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            when(dao.executor()).thenReturn(Runnable::run);
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entity, List.of("orders"), true);

            verify(dao).executor();
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_LoopsEach() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders", "addresses"));

            verify(dao).loadJoinEntities(entities, "orders");
            verify(dao).loadJoinEntities(entities, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_EmptyEntitiesShortCircuits() {
        // The names are checked also with no entities; this mocked DAO has no join metadata, so the check is stubbed out.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

            dao.loadJoinEntities(List.<TestEntity> of(), List.of("orders"));
            Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyCollection());

        dao.loadJoinEntities(entities, List.of("orders"), false);

        verify(dao).loadJoinEntities(entities, List.of("orders"));
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_WithExecutor_RunsLoad() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entities, "orders");
            verify(dao).loadJoinEntities(entities, "addresses");
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_WithExecutor_EmptyShortCircuits() {
        // The names are checked also with no entities; this mocked DAO has no join metadata, so the check is stubbed out.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

            dao.loadJoinEntities(List.<TestEntity> of(), List.of("orders"), Runnable::run);
            Mockito.verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<List<TestEntity>> any(), ArgumentMatchers.anyString());
        }
    }

    @Test
    public void testLoadJoinEntities_Entities_PropNames_InParallelTrue_UsesExecutor() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            when(dao.executor()).thenReturn(Runnable::run);
            doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntities(entities, List.of("orders"), true);

            verify(dao).executor();
        }
    }

    @Test
    public void testLoadAllJoinEntities_Entity_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadAllJoinEntities(entity);

        dao.loadAllJoinEntities(entity, false);

        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testLoadAllJoinEntities_Entity_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntities(entity, true);

        verify(dao).executor();
    }

    @Test
    public void testLoadAllJoinEntities_Entities_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadAllJoinEntities(entities);

        dao.loadAllJoinEntities(entities, false);

        verify(dao).loadAllJoinEntities(entities);
    }

    @Test
    public void testLoadAllJoinEntities_Entities_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntities(entities, true);

        verify(dao).executor();
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_LoopsEach() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), ArgumentMatchers.anyString());

            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "addresses"));

            verify(dao).loadJoinEntitiesIfAbsent(entity, "orders");
            verify(dao).loadJoinEntitiesIfAbsent(entity, "addresses");
        }
    }

    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_RechecksBeforeLoading() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_InvalidNameRejectedBeforeAnyTaskSubmitted() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_EmptyNameRejectedAndLoadedPropSkipped() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_LoopsEach() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entities), ArgumentMatchers.anyString());

            dao.loadJoinEntitiesIfAbsent(entities, List.of("orders", "addresses"));

            verify(dao).loadJoinEntitiesIfAbsent(entities, "orders");
            verify(dao).loadJoinEntitiesIfAbsent(entities, "addresses");
        }
    }

    // stream variants load joins while flattening split batches.
    @Test
    public void testStream_LoadsSingleJoinEntityClass() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testStream_LoadsCollectionOfJoinEntityClasses() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testStream_LoadsAllJoinEntitiesWhenRequested() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Condition condition = Mockito.mock(Condition.class);

        when(dao.stream((Collection<String>) null, condition)).thenReturn(com.landawn.abacus.util.stream.Stream.of(entity));

        List<TestEntity> result = dao.stream(null, false, condition).toList();

        assertEquals(1, result.size());
    }

    // loadJoinEntities(Collection, String) — delegates to 3-param
    @Test
    public void testLoadJoinEntities_Entities_PropNameOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntities(eq(entities), eq("orders"), isNull());

        dao.loadJoinEntities(entities, "orders");

        verify(dao).loadJoinEntities(entities, "orders", null);
    }

    // loadJoinEntitiesIfAbsent(T, String) — delegates to 3-param
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNameOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entity), eq("profile"), isNull());

        dao.loadJoinEntitiesIfAbsent(entity, "profile");

        verify(dao).loadJoinEntitiesIfAbsent(entity, "profile", null);
    }

    // loadJoinEntitiesIfAbsent(Collection, String) — delegates to 3-param
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNameOnly_DelegatesTo3Param() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).loadJoinEntitiesIfAbsent(eq(entities), eq("orders"), isNull());

        dao.loadJoinEntitiesIfAbsent(entities, "orders");

        verify(dao).loadJoinEntitiesIfAbsent(entities, "orders", null);
    }

    // loadJoinEntitiesIfAbsent(T, Collection<String>) — empty prop names short-circuits
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        dao.loadJoinEntitiesIfAbsent(entity, List.<String> of());
        Mockito.verify(dao, Mockito.never()).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.anyString());
    }

    // loadJoinEntitiesIfAbsent(T, Collection<String>, boolean) — false branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        dao.loadJoinEntitiesIfAbsent(entity, List.of("orders"), false);

        verify(dao).loadJoinEntitiesIfAbsent(entity, List.of("orders"));
    }

    // loadJoinEntitiesIfAbsent(T, Collection<String>, boolean) — true branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao)
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection(),
                        ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadJoinEntitiesIfAbsent(entity, List.of("orders"), true);

        verify(dao).executor();
    }

    // loadJoinEntitiesIfAbsent(T, Collection<String>, Executor) — runs load in parallel
    @Test
    public void testloadJoinEntitiesIfAbsent_Entity_PropNames_WithExecutor_RunsLoad() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            entity.setOrders("existing"); // non-null so filter skips
            entity.setAddresses(null); // null so filter includes
            doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.anyString(), isNull());

            dao.loadJoinEntitiesIfAbsent(entity, List.of("orders", "addresses"), Runnable::run);

            verify(dao).loadJoinEntities(entity, "addresses", null);
            Mockito.verify(dao, Mockito.never()).loadJoinEntities(eq(entity), eq("orders"), isNull());
        }
    }

    // loadJoinEntitiesIfAbsent(Collection, Collection<String>, boolean) — false branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entities), ArgumentMatchers.anyCollection());

        dao.loadJoinEntitiesIfAbsent(entities, List.of("orders"), false);

        verify(dao).loadJoinEntitiesIfAbsent(entities, List.of("orders"));
    }

    // loadJoinEntitiesIfAbsent(Collection, Collection<String>, boolean) — true branch
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao)
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(),
                        ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadJoinEntitiesIfAbsent(entities, List.of("orders"), true);

        verify(dao).executor();
    }

    // loadJoinEntitiesIfAbsent(Collection, Collection<String>, Executor) — runs load in parallel
    @Test
    public void testloadJoinEntitiesIfAbsent_Entities_PropNames_WithExecutor_RunsLoad() {
        // The executor overloads check every name against the join metadata (JoinInfo) before any task runs; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            List<TestEntity> entities = List.of(new TestEntity());
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.anyString());

            try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
                daoUtil.when(() -> DaoUtil.distinctSnapshot(ArgumentMatchers.any())).thenCallRealMethod();
                daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
                daoUtil.when(() -> DaoUtil.checkEntitiesNotNullAndGetFirst(ArgumentMatchers.any())).thenCallRealMethod();
                dao.loadJoinEntitiesIfAbsent(entities, List.of("orders", "addresses"), Runnable::run);

                verify(dao).loadJoinEntitiesIfAbsent(entities, "orders");
                verify(dao).loadJoinEntitiesIfAbsent(entities, "addresses");
            }
        }
    }

    // loadAllJoinEntitiesIfAbsent(T, boolean) — false branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entity_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(entity);

        dao.loadAllJoinEntitiesIfAbsent(entity, false);

        verify(dao).loadAllJoinEntitiesIfAbsent(entity);
    }

    // loadAllJoinEntitiesIfAbsent(T, boolean) — true branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entity_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntitiesIfAbsent(entity, true);

        verify(dao).executor();
    }

    // loadAllJoinEntitiesIfAbsent(T, Executor) — delegates to propNames overload
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entity_WithExecutor_DelegatesToPropNames() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            Map<String, JoinInfo> joinInfoMap = Map.of("orders", Mockito.mock(JoinInfo.class));
            daoUtil.when(() -> DaoUtil.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(joinInfoMap);
            doNothing().when(dao)
                    .loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.<Collection<String>> any(),
                            ArgumentMatchers.<java.util.concurrent.Executor> any());

            dao.loadAllJoinEntitiesIfAbsent(entity, Runnable::run);

            verify(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entity), ArgumentMatchers.<Collection<String>> any(),
                    ArgumentMatchers.<java.util.concurrent.Executor> any());
        }
    }

    // loadAllJoinEntitiesIfAbsent(T) — delegates to propNames overload via DaoUtil
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entity_DelegatesToJoinEntityPropNames() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            Map<String, JoinInfo> joinInfoMap = Map.of("orders", Mockito.mock(JoinInfo.class));
            daoUtil.when(() -> DaoUtil.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(joinInfoMap);
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.same(entity), ArgumentMatchers.<Collection<String>> any());

            dao.loadAllJoinEntitiesIfAbsent(entity);

            verify(dao).loadJoinEntitiesIfAbsent(entity, joinInfoMap.keySet());
        }
    }

    // loadAllJoinEntitiesIfAbsent(Collection, boolean) — false branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_InParallelFalse() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(entities);

        dao.loadAllJoinEntitiesIfAbsent(entities, false);

        verify(dao).loadAllJoinEntitiesIfAbsent(entities);
    }

    // loadAllJoinEntitiesIfAbsent(Collection, boolean) — true branch
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_InParallelTrue_UsesExecutor() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        when(dao.executor()).thenReturn(Runnable::run);
        doNothing().when(dao).loadAllJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.<java.util.concurrent.Executor> any());

        dao.loadAllJoinEntitiesIfAbsent(entities, true);

        verify(dao).executor();
    }

    // loadAllJoinEntitiesIfAbsent(Collection) — empty entities short-circuits
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntitiesIfAbsent(List.<TestEntity> of());
        Mockito.verify(dao, Mockito.never())
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Collection<String>> any());
    }

    // loadAllJoinEntitiesIfAbsent(Collection) — delegates to propNames overload via DaoUtil
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_DelegatesToJoinEntityPropNames() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            Map<String, JoinInfo> joinInfoMap = Map.of("orders", Mockito.mock(JoinInfo.class));
            daoUtil.when(() -> DaoUtil.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(joinInfoMap);
            doNothing().when(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.<Collection<String>> any());

            dao.loadAllJoinEntitiesIfAbsent(entities);

            verify(dao).loadJoinEntitiesIfAbsent(entities, joinInfoMap.keySet());
        }
    }

    // loadAllJoinEntitiesIfAbsent(Collection, Executor) — empty entities short-circuits
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_WithExecutor_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadAllJoinEntitiesIfAbsent(List.<TestEntity> of(), Runnable::run);
        Mockito.verify(dao, Mockito.never())
                .loadJoinEntitiesIfAbsent(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Collection<String>> any(),
                        ArgumentMatchers.<java.util.concurrent.Executor> any());
    }

    // loadAllJoinEntitiesIfAbsent(Collection, Executor) — delegates to propNames overload via DaoUtil
    @Test
    public void testloadAllJoinEntitiesIfAbsent_Entities_WithExecutor_DelegatesToPropNames() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            Map<String, JoinInfo> joinInfoMap = Map.of("orders", Mockito.mock(JoinInfo.class));
            daoUtil.when(() -> DaoUtil.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(joinInfoMap);
            doNothing().when(dao)
                    .loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.<Collection<String>> any(),
                            ArgumentMatchers.<java.util.concurrent.Executor> any());

            dao.loadAllJoinEntitiesIfAbsent(entities, Runnable::run);

            verify(dao).loadJoinEntitiesIfAbsent(ArgumentMatchers.eq(entities), ArgumentMatchers.<Collection<String>> any(),
                    ArgumentMatchers.<java.util.concurrent.Executor> any());
        }
    }

    // list(Collection, Class, Condition) — large result set triggers runByBatch
    @Test
    public void testList_SingleJoinEntityClass_LargeBatch() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        final java.util.List<TestEntity> largeEntities = new java.util.ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());

        List<TestEntity> result = dao.list(null, String.class, condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // list(Collection, Collection<Class>, Condition) — large result set triggers runByBatch
    @Test
    public void testList_CollectionOfJoinEntityClasses_LargeBatch() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        final java.util.List<TestEntity> largeEntities = new java.util.ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());

        List<TestEntity> result = dao.list(null, List.of(String.class, Integer.class), condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // list(Collection, boolean, Condition) — large result set triggers runByBatch for all entities
    @Test
    public void testList_AllJoinEntities_LargeBatch() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        final java.util.List<TestEntity> largeEntities = new java.util.ArrayList<>();
        for (int i = 0; i < 201; i++) {
            largeEntities.add(new TestEntity());
        }

        when(dao.list((Collection<String>) null, condition)).thenReturn(largeEntities);
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        List<TestEntity> result = dao.list(null, true, condition);

        assertNotNull(result);
        assertEquals(201, result.size());
    }

    // ---- loadJoinEntities(T, Class<?>, Collection<String>) — UncheckedJoinEntityHelper L470-480 ----

    // Resolves prop names by type and delegates to the per-prop overload for each match.
    @Test
    public void testLoadJoinEntities_EntityByClass_WithSelectProps_RunsLoop() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        List<String> selectProps = List.of("id");
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(TestUncheckedJoinDao.class).when(dao).targetDaoInterface();
        Mockito.doReturn("test_entity").when(dao).targetTableName();
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.same(entity), ArgumentMatchers.anyString(), ArgumentMatchers.eq(selectProps));

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            // Keep the routing callback live while stubbing the join metadata.
            daoUtil.when(() -> DaoUtil.callPinned(ArgumentMatchers.same(dao), ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                    ArgumentMatchers.eq(String.class))).thenReturn(List.of("orders", "addresses"));

            dao.loadJoinEntities(entity, String.class, selectProps);

            verify(dao).loadJoinEntities(entity, "orders", selectProps);
            verify(dao).loadJoinEntities(entity, "addresses", selectProps);
        }
    }

    // No joined property of the requested type → IllegalArgumentException from N.checkArgument (L475).
    @Test
    public void testLoadJoinEntities_EntityByClass_NoJoinPropOfType_Throws() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(TestUncheckedJoinDao.class).when(dao).targetDaoInterface();
        Mockito.doReturn("test_entity").when(dao).targetTableName();

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(new ArrayList<>());

            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(entity, Integer.class, List.of("id")));
        }
    }

    // ---- loadJoinEntities(Collection<T>, Class<?>, Collection<String>) — L526-540 ----

    // Empty input collection short-circuits before any prop-name resolution (L529).
    @Test
    public void testLoadJoinEntities_EntitiesByClass_EmptyShortCircuits() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

        dao.loadJoinEntities(new ArrayList<>(), String.class, List.of("id"));

        // No interaction with the per-prop overload because the collection was empty.
        verify(dao, Mockito.never()).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.<Collection<String>> any());
    }

    // Non-empty collection resolves prop names and delegates to the per-prop batch overload (L532-540).
    @Test
    public void testLoadJoinEntities_EntitiesByClass_WithSelectProps_RunsLoop() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> selectProps = List.of("id");
        Mockito.doReturn(TestEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(TestUncheckedJoinDao.class).when(dao).targetDaoInterface();
        Mockito.doReturn("test_entity").when(dao).targetTableName();
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.eq(entities), ArgumentMatchers.anyString(), ArgumentMatchers.eq(selectProps));

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            daoUtil.when(() -> DaoUtil.snapshotJoinOwners(entities)).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.snapshotArguments(ArgumentMatchers.any())).thenCallRealMethod();
            daoUtil.when(() -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                    ArgumentMatchers.eq(String.class))).thenReturn(List.of("orders"));

            dao.loadJoinEntities(entities, String.class, selectProps);

            verify(dao).loadJoinEntities(entities, "orders", selectProps);
        }
    }

    // ---- deleteJoinEntities(Collection<T>, Class<?>) — empty input must short-circuit BEFORE prop-name resolution ----

    // Regression: the unchecked twin used to resolve join-prop names (and throw IllegalArgumentException when none of
    // the requested type existed) BEFORE checking for an empty collection, diverging from the checked JoinEntityHelper
    // twin which returns 0 for empty input regardless of join configuration. An empty collection must be a pure no-op.
    @Test
    public void testDeleteJoinEntities_Entity_Class_MultiProp_ThrowsOnOverflow() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestUncheckedJoinDao.class);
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

    @Test
    public void testDeleteJoinEntities_Entity_PropNames_MultiProp_ThrowsOnOverflow() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    @Test
    public void testDeleteJoinEntities_Entities_PropNames_MultiProp_ThrowsOnOverflow() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testDeleteJoinEntities_MultiProp_PreservesPrimaryFailureWhenRollbackFails() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            TestEntity entity = new TestEntity();
            DataSource dataSource = Mockito.mock(DataSource.class);
            SqlTransaction tran = Mockito.mock(SqlTransaction.class);

            when(dao.dataSource()).thenReturn(dataSource);

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
                jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

                final IllegalStateException primary = new IllegalStateException("primary delete failure");
                Mockito.doThrow(primary).when(dao).deleteJoinEntities(entity, "orders");
                Mockito.doThrow(new UncheckedSQLException(new SQLException("rollback failed"))).when(tran).rollbackIfNotCommitted();

                final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                        () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses")));

                assertSame(primary, thrown, "the primary delete failure must propagate, not the rollback failure");
                assertEquals(1, thrown.getSuppressed().length, "the rollback failure should be attached as suppressed");
            }
        }
    }

    @Test
    public void testDeleteJoinEntities_MultiProp_IgnoresSelfSuppressionFromRollback() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    // ---- success paths of the four transactional multi-prop delete overloads (mirror JoinEntityHelperTest) ----

    // deleteJoinEntities(T, Class<?>) - multi propName transaction path
    @Test
    public void testDeleteJoinEntities_Entity_Class_MultiProp() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestUncheckedJoinDao.class);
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
            verify(dao).deleteJoinEntities(entity, "orders");
            verify(dao).deleteJoinEntities(entity, "addresses");
            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    // deleteJoinEntities(Collection<T>, Class<?>) - multi propName transaction path
    @Test
    public void testDeleteJoinEntities_CollectionEntity_Class_MultiProp() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestUncheckedJoinDao.class);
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
            verify(dao).deleteJoinEntities(entities, "orders");
            verify(dao).deleteJoinEntities(entities, "addresses");
            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    @Test
    public void testDeleteJoinEntities_CollectionEntity_Class_MultiProp_ThrowsOnOverflow() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        DataSource dataSource = Mockito.mock(DataSource.class);
        SqlTransaction tran = Mockito.mock(SqlTransaction.class);

        when(dao.targetDaoInterface()).thenReturn(TestUncheckedJoinDao.class);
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
            doReturn(Integer.MAX_VALUE).when(dao).deleteJoinEntities(entities, "orders");
            doReturn(1).when(dao).deleteJoinEntities(entities, "addresses");

            assertThrows(ArithmeticException.class, () -> dao.deleteJoinEntities(entities, String.class));

            verify(tran, Mockito.never()).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    // deleteJoinEntities(T, Collection<String>) - multi propName transaction path
    @Test
    public void testDeleteJoinEntities_Entity_PropNames_MultiProp() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
                verify(dao).deleteJoinEntities(entity, "orders");
                verify(dao).deleteJoinEntities(entity, "addresses");
                verify(tran).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    // deleteJoinEntities(Collection<T>, Collection<String>) - multi propName transaction path
    @Test
    public void testDeleteJoinEntities_Entities_PropNames_MultiProp() {
        // The overloads of several names check every name against the join metadata (JoinInfo) first; this mocked DAO
        // has none, so the check is stubbed out here.
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
                verify(dao).deleteJoinEntities(entities, "orders");
                verify(dao).deleteJoinEntities(entities, "addresses");
                verify(tran).commit();
                verify(tran).rollbackIfNotCommitted();
            }
        }
    }

    @Test
    public void testDeleteJoinEntities_EntitiesByClass_EmptyShortCircuitsBeforePropLookup() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class)) {
            // Even when no join property of the requested type exists, an empty collection returns 0 without throwing.
            daoUtil.when(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(new ArrayList<>());

            int result = dao.deleteJoinEntities(new ArrayList<>(), String.class);

            assertEquals(0, result);
            // The short-circuit must happen before any prop-name resolution.
            daoUtil.verify(
                    () -> DaoUtil.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()),
                    Mockito.never());
        }
    }

    // Validate every entity before looking up a property or invoking a getter on an earlier entity.
    @Test
    @Tag("2025")
    public void testloadJoinEntitiesIfAbsent_CollectionEntity_NullFirstElement_ThrowsIae() {
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
        TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
        final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
        final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

            final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            doReturn(dataSource).when(dao).dataSource();
            final TestEntity entity = new TestEntity();
            final UncheckedSQLException failure = new UncheckedSQLException(new SQLException("orders are still referenced"));
            Mockito.doThrow(failure).when(dao).deleteJoinEntities(entity, "orders");
            final List<Runnable> submitted = new ArrayList<>();
            // Runs what it is given, so that a delete handed to it shows (instead of waiting forever for its future).
            final Executor executor = command -> {
                submitted.add(command);
                command.run();
            };

            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

            try {
                assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.deleteJoinEntities(entity, List.of("orders", "addresses"), executor)));
                verify(dao, Mockito.never()).deleteJoinEntities(entity, "addresses");
                assertTrue(submitted.isEmpty(), "no task went to the executor");
                assertEquals(com.landawn.abacus.jdbc.SqlTransaction.Status.MARKED_ROLLBACK, tran.status());

                // The collection overload too.
                Mockito.doThrow(failure).when(dao).deleteJoinEntities(List.of(entity), "orders");
                assertSame(failure,
                        assertThrows(UncheckedSQLException.class, () -> dao.deleteJoinEntities(List.of(entity), List.of("orders", "addresses"), executor)));
                verify(dao, Mockito.never()).deleteJoinEntities(List.of(entity), "addresses");
                assertTrue(submitted.isEmpty());
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }
    }

    @Test
    public void testDuplicateJoinClassesAndPropNames_AreDeduplicated() {
        final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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
            final TestUncheckedJoinDao propDao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
            doReturn(Mockito.mock(javax.sql.DataSource.class)).when(propDao).dataSource();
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

            assertEquals(4, submitted.size());
            verify(propDao, Mockito.times(2)).loadJoinEntities(entity, "orders");
            verify(propDao, Mockito.times(2)).loadJoinEntities(entities, "orders");
            verify(propDao, Mockito.times(2)).deleteJoinEntities(entity, "orders");
            verify(propDao, Mockito.times(2)).deleteJoinEntities(entities, "orders");
        }
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_RejectsNonCanonicalPropertyNameEvenWhenLoadedOrEmpty() {
        final TestUncheckedJoinDao dao = Mockito.mock(TestUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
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

    // ---- Checked SQLException wrapping & routing cleanup on unchecked join helpers ----

    interface UncheckedParentDao extends UncheckedDao<JoinedParent, UncheckedParentDao>, UncheckedJoinEntityHelper<JoinedParent, UncheckedParentDao> {
    }

    interface UncheckedCrudParentDao
            extends UncheckedCrudDao<JoinedParent, Long, UncheckedCrudParentDao>, UncheckedCrudJoinEntityHelper<JoinedParent, Long, UncheckedCrudParentDao> {
    }

    @Data
    public static class JoinedParent {
        @Id
        private long id = 7;
        private String label;
        @JoinedBy("id=parentId")
        private List<JoinedChild> children;
    }

    @Data
    public static class JoinedChild {
        @Id
        private long id;
        private long parentId;
    }

    private static UncheckedParentDao uncheckedParentDao() {
        final UncheckedParentDao dao = mock(UncheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(JoinedParent.class).when(dao).targetEntityClass();
        doReturn(UncheckedParentDao.class).when(dao).targetDaoInterface();
        doReturn("parent").when(dao).targetTableName();
        return dao;
    }

    private static UncheckedCrudParentDao uncheckedCrudParentDao() {
        final UncheckedCrudParentDao dao = mock(UncheckedCrudParentDao.class, CALLS_REAL_METHODS);
        doReturn(JoinedParent.class).when(dao).targetEntityClass();
        doReturn(UncheckedCrudParentDao.class).when(dao).targetDaoInterface();
        doReturn("parent").when(dao).targetTableName();
        return dao;
    }

    @SuppressWarnings("deprecation")
    @ParameterizedTest(name = "{0}")
    @MethodSource("uncheckedDelegations")
    void checkedFailureFromDelegate_isWrappedExactlyOnce(final String description, final Consumer<UncheckedParentDao> operation,
            final Consumer<UncheckedParentDao> delegate) {
        final UncheckedParentDao dao = uncheckedParentDao();
        final SQLException failure = new SQLException("join failed", "40001");
        // Model a DAO extension that propagates a checked exception through a narrowed throws clause.
        delegate.accept(doAnswer(invocation -> {
            throw failure;
        }).when(dao));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> operation.accept(dao)).getCause());
        delegate.accept(verify(dao));
    }

    @Test
    void loadJoinEntitiesIfAbsent_duplicateNames_loadsOneMissingPropertyOnceWithoutDataSourceLookup() {
        final UncheckedParentDao dao = uncheckedParentDao();
        final JoinedParent parent = new JoinedParent();
        final List<JoinedParent> parents = List.of(parent);
        final List<String> duplicate = List.of("children", "children");
        doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "children");
        doNothing().when(dao).loadJoinEntitiesIfAbsent(parents, "children");

        dao.loadJoinEntitiesIfAbsent(parent, duplicate);
        dao.loadJoinEntitiesIfAbsent(parents, duplicate);

        verify(dao).loadJoinEntitiesIfAbsent(parent, "children");
        verify(dao).loadJoinEntitiesIfAbsent(parents, "children");
        verify(dao, never()).dataSource();
    }

    @SuppressWarnings("deprecation")
    @Test
    void loadJoinEntitiesIfAbsent_existingEmptyCollection_skipsLookupAndSubmission() {
        final UncheckedParentDao dao = uncheckedParentDao();
        final JoinedParent parent = new JoinedParent();
        parent.setChildren(List.of());
        final Executor executor = mock(Executor.class);
        dao.loadJoinEntitiesIfAbsent(parent, List.of("children"), executor);
        dao.loadJoinEntitiesIfAbsent(Set.of(parent), "children", null);

        verify(dao, never()).dataSource();
        verify(dao, never()).loadJoinEntitiesIfAbsent(parent, "children");
        verify(dao, never()).loadJoinEntities(Set.of(parent), "children", null);
        verifyNoInteractions(executor);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("uncheckedQueries")
    void checkedFailureFromParentReadReleasesTheRouteAndRestoresTheOuterRead(final String name, final Consumer<UncheckedCrudParentDao> query,
            final Consumer<UncheckedCrudParentDao> parentRead) throws SQLException {
        final UncheckedCrudParentDao outer = mock(UncheckedCrudParentDao.class, CALLS_REAL_METHODS);
        final UncheckedCrudParentDao dao = uncheckedCrudParentDao();
        final DataSource source = mock(DataSource.class);
        final SQLException failure = new SQLException("parent read failed", "40001");
        doReturn(source).when(dao).dataSource();

        // A custom delegate can throw a checked failure despite the narrower unchecked DAO signature.
        parentRead.accept(doAnswer(invocation -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            assertTrue(JoinTasks.isReadingParent(dao));
            assertFalse(JoinTasks.isReadingParent(outer));
            throw failure;
        }).when(dao));

        JoinTasks.callPinned(outer, () -> {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> query.accept(dao)).getCause());
            assertTrue(JoinTasks.isReadingParent(outer));
            assertFalse(JoinTasks.isReadingParent(dao));
            assertNull(DaoUtil.pinnedDataSource(dao));
            return null;
        });

        assertFalse(JoinTasks.isReadingParent(outer));
        verify(dao).dataSource();
        parentRead.accept(verify(dao));
    }

    @SuppressWarnings("deprecation")
    @ParameterizedTest(name = "{0}")
    @MethodSource("uncheckedJoinOperations")
    void checkedJoinFailureKeepsItsCauseAndDoesNotRetryOnTheExecutor(final String name, final Consumer<UncheckedCrudParentDao> operation,
            final Consumer<UncheckedCrudParentDao> delegate) {
        final UncheckedCrudParentDao dao = uncheckedCrudParentDao();
        final SQLException failure = new SQLException("join failed", "40001");
        delegate.accept(doAnswer(invocation -> {
            throw failure;
        }).when(dao));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> operation.accept(dao)).getCause());
        delegate.accept(verify(dao));
        verify(dao, never()).executor();
    }

    @SuppressWarnings("deprecation")
    @Test
    void emptyParallelSelectionSkipsExecutorAndSourceResolution() {
        final UncheckedCrudParentDao dao = uncheckedCrudParentDao();
        final JoinedParent parent = new JoinedParent();
        dao.loadJoinEntities(parent, List.of(), true);
        dao.loadJoinEntitiesIfAbsent(parent, List.of(), true);

        verify(dao, never()).executor();
        verify(dao, never()).dataSource();
    }

    @SuppressWarnings("deprecation")
    private static Stream<Arguments> uncheckedDelegations() {
        final JoinedParent parent = new JoinedParent();
        final List<JoinedParent> parents = List.of(parent);
        final Set<String> names = Set.of("children");
        final List<String> selection = List.of("id");
        final Executor executor = Runnable::run;
        return Stream.of(delegation("load all", d -> d.loadAllJoinEntities(parent), d -> d.loadJoinEntities(parent, names)),
                delegation("load all with executor", d -> d.loadAllJoinEntities(parent, executor), d -> d.loadJoinEntities(parent, names, executor)),
                delegation("batch load all", d -> d.loadAllJoinEntities(parents), d -> d.loadJoinEntities(parents, names)),
                delegation("batch load all with executor", d -> d.loadAllJoinEntities(parents, executor), d -> d.loadJoinEntities(parents, names, executor)),
                delegation("load missing by type", d -> d.loadJoinEntitiesIfAbsent(parent, JoinedChild.class, selection),
                        d -> d.loadJoinEntitiesIfAbsent(parent, "children", selection)),
                delegation("batch load missing by type", d -> d.loadJoinEntitiesIfAbsent(parents, JoinedChild.class, selection),
                        d -> d.loadJoinEntitiesIfAbsent(parents, "children", selection)),
                delegation("load missing by name", d -> d.loadJoinEntitiesIfAbsent(parent, names), d -> d.loadJoinEntitiesIfAbsent(parent, "children")),
                delegation("batch load missing by name", d -> d.loadJoinEntitiesIfAbsent(parents, names), d -> d.loadJoinEntitiesIfAbsent(parents, "children")),
                delegation("resolve route before submission", d -> d.loadJoinEntitiesIfAbsent(parent, names, executor), UncheckedParentDao::dataSource),
                delegation("resolve batch route before submission", d -> d.loadJoinEntitiesIfAbsent(parents, names, executor), UncheckedParentDao::dataSource),
                delegation("load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parent), d -> d.loadJoinEntitiesIfAbsent(parent, names)),
                delegation("load all missing with executor", d -> d.loadAllJoinEntitiesIfAbsent(parent, executor),
                        d -> d.loadJoinEntitiesIfAbsent(parent, names, executor)),
                delegation("batch load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parents), d -> d.loadJoinEntitiesIfAbsent(parents, names)),
                delegation("batch load all missing with executor", d -> d.loadAllJoinEntitiesIfAbsent(parents, executor),
                        d -> d.loadJoinEntitiesIfAbsent(parents, names, executor)),
                delegation("delete all", d -> d.deleteAllJoinEntities(parent), d -> d.deleteJoinEntities(parent, names)),
                delegation("delete all with executor", d -> d.deleteAllJoinEntities(parent, executor), d -> d.deleteJoinEntities(parent, names, executor)),
                delegation("batch delete all", d -> d.deleteAllJoinEntities(parents), d -> d.deleteJoinEntities(parents, names)),
                delegation("batch delete all with executor", d -> d.deleteAllJoinEntities(parents, executor),
                        d -> d.deleteJoinEntities(parents, names, executor)));
    }

    @SuppressWarnings("deprecation")
    private static Stream<Arguments> uncheckedJoinOperations() {
        final JoinedParent parent = new JoinedParent();
        parent.setId(3L);
        final JoinedParent loaded = new JoinedParent();
        loaded.setChildren(List.of());
        final List<JoinedParent> parents = List.of(parent);
        final List<String> selection = List.of("id");
        final List<String> names = List.of("children");

        return Stream.of(
                crudOp("load by type", d -> d.loadJoinEntities(parent, JoinedChild.class, selection), d -> d.loadJoinEntities(parent, "children", selection)),
                crudOp("batch load by type", d -> d.loadJoinEntities(parents, JoinedChild.class, selection),
                        d -> d.loadJoinEntities(parents, "children", selection)),
                crudOp("load by name", d -> d.loadJoinEntities(parent, names), d -> d.loadJoinEntities(parent, "children")),
                crudOp("batch load by name", d -> d.loadJoinEntities(parents, names), d -> d.loadJoinEntities(parents, "children")),
                crudOp("load missing", d -> d.loadJoinEntitiesIfAbsent(parent, "children", selection), d -> d.loadJoinEntities(parent, "children", selection)),
                crudOp("load missing owners only", d -> d.loadJoinEntitiesIfAbsent(List.of(loaded, parent), "children", selection),
                        d -> d.loadJoinEntities(parents, "children", selection)),
                crudOp("sequential load", d -> d.loadJoinEntities(parent, names, false), d -> d.loadJoinEntities(parent, names)),
                crudOp("sequential batch load", d -> d.loadJoinEntities(parents, names, false), d -> d.loadJoinEntities(parents, names)),
                crudOp("sequential load all", d -> d.loadAllJoinEntities(parent, false), d -> d.loadAllJoinEntities(parent)),
                crudOp("sequential batch load all", d -> d.loadAllJoinEntities(parents, false), d -> d.loadAllJoinEntities(parents)),
                crudOp("sequential load missing", d -> d.loadJoinEntitiesIfAbsent(parent, names, false), d -> d.loadJoinEntitiesIfAbsent(parent, names)),
                crudOp("sequential batch load missing", d -> d.loadJoinEntitiesIfAbsent(parents, names, false),
                        d -> d.loadJoinEntitiesIfAbsent(parents, names)),
                crudOp("sequential load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parent, false), d -> d.loadAllJoinEntitiesIfAbsent(parent)),
                crudOp("sequential batch load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parents, false), d -> d.loadAllJoinEntitiesIfAbsent(parents)),
                crudOp("delete by type", d -> d.deleteJoinEntities(parent, JoinedChild.class), d -> d.deleteJoinEntities(parent, "children")),
                crudOp("batch delete by type", d -> d.deleteJoinEntities(parents, JoinedChild.class), d -> d.deleteJoinEntities(parents, "children")),
                crudOp("delete by name", d -> d.deleteJoinEntities(parent, names), d -> d.deleteJoinEntities(parent, "children")),
                crudOp("batch delete by name", d -> d.deleteJoinEntities(parents, names), d -> d.deleteJoinEntities(parents, "children")));
    }

    private static Stream<Arguments> uncheckedQueries() {
        final Condition filter = Filters.eq("id", 3L);
        final List<Long> ids = List.of(3L, 7L);
        final List<Class<?>> classes = List.of(JoinedChild.class, JoinedChild.class);
        final List<String> selection = List.of("label");
        // The requested label alone cannot identify a parent for the child lookup.
        final List<String> columns = List.of("label", "id");
        final Consumer<UncheckedCrudParentDao> first = d -> d.findFirst(columns, filter);
        final Consumer<UncheckedCrudParentDao> only = d -> d.findOnlyOne(columns, filter);
        final Consumer<UncheckedCrudParentDao> list = d -> d.list(columns, filter);
        final Consumer<UncheckedCrudParentDao> byId = d -> d.getOrNull(3L, columns);
        final Consumer<UncheckedCrudParentDao> batch = d -> d.batchGet(ids, columns, 1);

        return Stream.of(crudOp("findFirst by type", d -> d.findFirst(selection, JoinedChild.class, filter), first),
                crudOp("findFirst by types", d -> d.findFirst(selection, classes, filter), first),
                crudOp("findFirst with all joins", d -> d.findFirst(selection, true, filter), first),
                crudOp("findOnlyOne by type", d -> d.findOnlyOne(selection, JoinedChild.class, filter), only),
                crudOp("findOnlyOne by types", d -> d.findOnlyOne(selection, classes, filter), only),
                crudOp("findOnlyOne with all joins", d -> d.findOnlyOne(selection, true, filter), only),
                crudOp("list by type", d -> d.list(selection, JoinedChild.class, filter), list),
                crudOp("list by types", d -> d.list(selection, classes, filter), list),
                crudOp("list with all joins", d -> d.list(selection, true, filter), list),
                crudOp("get by type", d -> d.get(3L, JoinedChild.class), d -> d.getOrNull(3L)),
                crudOp("get with all joins", d -> d.get(3L, true), d -> d.getOrNull(3L)),
                crudOp("projected get by type", d -> d.get(3L, selection, JoinedChild.class), byId),
                crudOp("projected get by types", d -> d.get(3L, selection, classes), byId),
                crudOp("projected get with all joins", d -> d.get(3L, selection, true), byId),
                crudOp("batchGet by type", d -> d.batchGet(ids, selection, JoinedChild.class, 1), batch),
                crudOp("batchGet by types", d -> d.batchGet(ids, selection, classes, 1), batch),
                crudOp("batchGet with all joins", d -> d.batchGet(ids, selection, true, 1), batch));
    }

    private static Arguments delegation(final String description, final Consumer<UncheckedParentDao> operation, final Consumer<UncheckedParentDao> delegate) {
        return Arguments.of(description, operation, delegate);
    }

    private static Arguments crudOp(final String description, final Consumer<UncheckedCrudParentDao> operation,
            final Consumer<UncheckedCrudParentDao> delegate) {
        return Arguments.of(description, operation, delegate);
    }

}
