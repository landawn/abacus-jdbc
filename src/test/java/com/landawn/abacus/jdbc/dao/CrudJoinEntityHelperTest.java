package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.util.u.Optional;

public class CrudJoinEntityHelperTest extends TestBase {

    interface TestCrudJoinDao extends CrudDao<TestEntity, Long, TestCrudJoinDao>, CrudJoinEntityHelper<TestEntity, Long, TestCrudJoinDao> {
    }

    static final class TestEntity {
    }

    @Test
    public void testGet_LoadsRequestedJoinEntity() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(7L)).thenReturn(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        Optional<TestEntity> result = dao.get(7L, String.class);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).getOrNull(7L);
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testGet_LoadsAllJoinEntitiesWhenRequested() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(8L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);

        Optional<TestEntity> result = dao.get(8L, null, true);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testBatchGet_UsesDefaultBatchSize() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, null, String.class, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, String.class));
    }

    @Test
    public void testGet_UsesJoinEntityClassOverload() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(9L, null, String.class)).thenReturn(entity);

        Optional<TestEntity> result = dao.get(9L, null, String.class);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
    }

    @Test
    public void testGet_UsesCollectionJoinEntityOverloads() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(10L)).thenReturn(entity);
        when(dao.getOrNull(11L, (Collection<String>) null)).thenReturn(entity);
        when(dao.getOrNull(12L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);
        doNothing().when(dao).loadJoinEntities(entity, Integer.class);

        assertSame(entity, dao.get(10L, true).orElseNull());
        assertSame(entity, dao.get(11L, null, List.of(String.class, Integer.class)).orElseNull());
        assertSame(entity, dao.getOrNull(12L, null, List.of(String.class, Integer.class)));

        verify(dao).loadAllJoinEntities(entity);
        verify(dao, times(2)).loadJoinEntities(entity, String.class);
        verify(dao, times(2)).loadJoinEntities(entity, Integer.class);
    }

    @Test
    public void testGett_SkipsJoinLoadingForNullResultsOrDisabledFlags() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(13L)).thenReturn(null);
        when(dao.getOrNull(14L, List.of("id"))).thenReturn(entity);
        when(dao.getOrNull(15L, List.of("id"))).thenReturn(entity);

        assertNull(dao.getOrNull(13L, true));
        assertSame(entity, dao.getOrNull(14L, List.of("id"), false));
        assertSame(entity, dao.getOrNull(15L, List.of("id"), List.of()));

        verify(dao, never()).loadAllJoinEntities(entity);
        verify(dao, never()).loadJoinEntities(eq(entity), eq(String.class));
    }

    @Test
    public void testBatchGet_UsesDefaultBatchSizeForAdditionalOverloads() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<String> selectPropNames = List.of("name");
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, null, true, JdbcUtil.DEFAULT_BATCH_SIZE);
        Mockito.doReturn(entities).when(dao).batchGet(ids, selectPropNames, String.class, JdbcUtil.DEFAULT_BATCH_SIZE);
        Mockito.doReturn(entities).when(dao).batchGet(ids, selectPropNames, List.of(String.class, Integer.class), JdbcUtil.DEFAULT_BATCH_SIZE);
        Mockito.doReturn(entities).when(dao).batchGet(ids, selectPropNames, true, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, true));
        assertEquals(entities, dao.batchGet(ids, selectPropNames, String.class));
        assertEquals(entities, dao.batchGet(ids, selectPropNames, List.of(String.class, Integer.class)));
        assertEquals(entities, dao.batchGet(ids, selectPropNames, true));
    }

    @Test
    public void testBatchGet_LoadsJoinEntitiesWithinSingleBatch() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        Collection<String> selectPropNames = null;
        List<TestEntity> entities = List.of(new TestEntity(), new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, selectPropNames, 2);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        assertEquals(entities, dao.batchGet(ids, selectPropNames, String.class, 2));
        assertEquals(entities, dao.batchGet(ids, selectPropNames, List.of(String.class, Integer.class), 2));
        assertEquals(entities, dao.batchGet(ids, selectPropNames, true, 2));

        verify(dao, times(2)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
        verify(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());
    }

    // getOrNull(id, joinEntitiesToLoad) with non-null result loads join entities (line 250 branch).
    @Test
    public void testGett_WithJoinClass_LoadsJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(16L)).thenReturn(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        assertSame(entity, dao.getOrNull(16L, String.class));
        verify(dao).loadJoinEntities(entity, String.class);
    }

    // getOrNull(id, boolean) with true loads all join entities (line 281 branch).
    @Test
    public void testGett_WithBooleanTrue_LoadsAllJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(17L)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);

        assertSame(entity, dao.getOrNull(17L, true));
        verify(dao).loadAllJoinEntities(entity);
    }

    // getOrNull(id, selectPropNames, joinEntitiesToLoad) with non-null result loads join entities (lines 314-315).
    @Test
    public void testGett_WithSelectPropNamesAndJoinClass_LoadsJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(18L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        assertSame(entity, dao.getOrNull(18L, null, String.class));
        verify(dao).loadJoinEntities(entity, String.class);
    }

    // getOrNull(id, selectPropNames, boolean) with true loads all join entities (line 386 branch).
    @Test
    public void testGett_WithSelectPropNamesAndBooleanTrue_LoadsAllJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(19L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);

        assertSame(entity, dao.getOrNull(19L, null, true));
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testBatchGet_LoadsJoinEntitiesAcrossBatches() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L, 3L);
        Collection<String> selectPropNames = null;
        List<TestEntity> entities = List.of(new TestEntity(), new TestEntity(), new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, selectPropNames, 2);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
        doNothing().when(dao).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());

        assertEquals(3, dao.batchGet(ids, selectPropNames, String.class, 2).size());
        assertEquals(3, dao.batchGet(ids, selectPropNames, List.of(String.class, Integer.class), 2).size());
        assertEquals(3, dao.batchGet(ids, selectPropNames, true, 2).size());

        verify(dao, times(4)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao, times(2)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
        verify(dao, times(2)).loadAllJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any());
    }

    // A null element in joinEntityClasses is rejected up front, naming the public parameter, before any lookup -
    // it used to fail only when join metadata was needed, or not at all when no row matched.
    @Test
    public void testCollectionOfClassesOverloads_NullElementRejectedEagerly() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Class<?>> classes = java.util.Arrays.asList(String.class, null);

        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.get(1L, null, classes))
                .getMessage()
                .contains("joinEntityClasses"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.getOrNull(1L, null, classes))
                .getMessage()
                .contains("joinEntityClasses"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), null, classes))
                .getMessage()
                .contains("joinEntityClasses"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), null, classes, 2))
                .getMessage()
                .contains("joinEntityClasses"));

        verify(dao, never()).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testEmptyIdsShortCircuitAndDuplicateJoinClassesDeduplicated() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);

        // The join metadata of a source selection is still resolved for empty ids (see
        // testEmptyIdsStillRejectInvalidJoinMetadata); this mocked DAO has none, so it is stubbed out (no join properties).
        try (org.mockito.MockedStatic<com.landawn.abacus.jdbc.JoinInfo> joinInfo = Mockito.mockStatic(com.landawn.abacus.jdbc.JoinInfo.class)) {
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), String.class, 2));
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), List.of(String.class, Integer.class), 2));
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), true, 2));
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of("name"), String.class, 0));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of("name"), (Class<?>) null, 2));
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());

        final TestEntity entity = new TestEntity();
        final List<Class<?>> dupClasses = List.of(String.class, Integer.class, String.class);
        when(dao.getOrNull(1L, (Collection<String>) null)).thenReturn(entity);
        Mockito.doReturn(List.of(entity)).when(dao).batchGet(List.of(1L), (Collection<String>) null, 2);
        doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.<Class<?>> any());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());

        assertSame(entity, dao.getOrNull(1L, null, dupClasses));
        assertEquals(1, dao.batchGet(List.of(1L), null, dupClasses, 2).size());
        verify(dao, times(1)).loadJoinEntities(entity, String.class);
        verify(dao, times(1)).loadJoinEntities(entity, Integer.class);
        verify(dao, times(1)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao, times(1)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
    }

    // BUG FIX (validation before early return): the empty-ids return of the batchGet overloads with source property names
    // ran before the join metadata of the source selection was resolved, so invalid join metadata (IAE) went unreported
    // for empty ids, while it was reported before that return was added. It is resolved first again; still no SQL runs.
    @Test
    public void testEmptyIdsStillRejectInvalidJoinMetadata() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");

        try (org.mockito.MockedStatic<com.landawn.abacus.jdbc.JoinInfo> joinInfo = Mockito.mockStatic(com.landawn.abacus.jdbc.JoinInfo.class)) {
            joinInfo.when(() -> com.landawn.abacus.jdbc.JoinInfo.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(),
                    ArgumentMatchers.any(), ArgumentMatchers.any())).thenThrow(invalid);
            joinInfo.when(() -> com.landawn.abacus.jdbc.JoinInfo.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenThrow(invalid);

            for (final List<Long> ids : java.util.Arrays.<List<Long>> asList(null, List.of())) {
                assertSame(invalid, org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> dao.batchGet(ids, List.of("name"), String.class, 2)));
                assertSame(invalid, org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> dao.batchGet(ids, List.of("name"), List.of(String.class), 2)));
                assertSame(invalid,
                        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), true, 2)));
                assertSame(invalid,
                        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), String.class)));

                // No join metadata is needed without a source selection, or without join entities to load.
                assertEquals(List.of(), dao.batchGet(ids, null, String.class, 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of(), List.of(String.class), 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of("name"), List.<Class<?>> of(), 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of("name"), false, 2));
            }
        }

        // A blank source property name is rejected for empty ids too.
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> dao.batchGet(List.of(), java.util.Arrays.asList("name", " "), String.class, 2));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> dao.batchGet(List.of(), java.util.Arrays.asList("name", null), true));
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());
    }
}
