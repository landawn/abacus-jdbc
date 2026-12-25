package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.util.u.Optional;

public class CrudJoinEntityHelperTest extends TestBase {

    interface TestCrudJoinDao extends CrudDao<TestEntity, Long, TestCrudJoinDao>, CrudJoinEntityHelper<TestEntity, Long, TestCrudJoinDao> {
    }

    interface OnlyCrudJoinHelper extends CrudJoinEntityHelper<TestEntity, Long, TestCrudJoinDao> {
    }

    static final class TestEntity {
    }

    // ---- get ----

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

    // ---- getOrNull ----

    @Test
    public void testGetOrNull_WithJoinClass_LoadsJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(16L)).thenReturn(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        assertSame(entity, dao.getOrNull(16L, String.class));
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testGetOrNull_WithJoinClass_NullResultSkipsJoinLoading() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.getOrNull(160L)).thenReturn(null);

        assertNull(dao.getOrNull(160L, String.class));
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<TestEntity> any(), eq(String.class));
    }

    @Test
    public void testGetOrNull_WithBooleanTrue_LoadsAllJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(17L)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);

        assertSame(entity, dao.getOrNull(17L, true));
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testGetOrNull_WithSelectPropNamesAndJoinClass_LoadsJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(18L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadJoinEntities(entity, String.class);

        assertSame(entity, dao.getOrNull(18L, null, String.class));
        verify(dao).loadJoinEntities(entity, String.class);
    }

    @Test
    public void testGetOrNull_WithSelectPropNamesAndBooleanTrue_LoadsAllJoinEntities() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(19L, (Collection<String>) null)).thenReturn(entity);
        doNothing().when(dao).loadAllJoinEntities(entity);

        assertSame(entity, dao.getOrNull(19L, null, true));
        verify(dao).loadAllJoinEntities(entity);
    }

    @Test
    public void testGetOrNull_SkipsJoinLoadingForNullResultsOrDisabledFlags() throws SQLException {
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

    // ---- batchGet ----

    @Test
    public void testBatchGet_UsesDefaultBatchSize() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<TestEntity> entities = List.of(new TestEntity());

        doReturn(entities).when(dao).batchGet(ids, null, String.class, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, String.class));
    }

    @Test
    public void testBatchGet_UsesDefaultBatchSizeForAdditionalOverloads() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<String> selectPropNames = List.of("name");
        List<TestEntity> entities = List.of(new TestEntity());

        doReturn(entities).when(dao).batchGet(ids, null, true, JdbcUtil.DEFAULT_BATCH_SIZE);
        doReturn(entities).when(dao).batchGet(ids, selectPropNames, String.class, JdbcUtil.DEFAULT_BATCH_SIZE);
        doReturn(entities).when(dao).batchGet(ids, selectPropNames, List.of(String.class, Integer.class), JdbcUtil.DEFAULT_BATCH_SIZE);
        doReturn(entities).when(dao).batchGet(ids, selectPropNames, true, JdbcUtil.DEFAULT_BATCH_SIZE);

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

        doReturn(entities).when(dao).batchGet(ids, selectPropNames, 2);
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

    @Test
    public void testBatchGet_LoadsJoinEntitiesAcrossBatches() throws SQLException {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L, 3L);
        Collection<String> selectPropNames = null;
        List<TestEntity> entities = List.of(new TestEntity(), new TestEntity(), new TestEntity());

        doReturn(entities).when(dao).batchGet(ids, selectPropNames, 2);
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

    // ---- Validation & deduplication ----

    @Test
    public void testCollectionOfClassesOverloads_NullElementRejectedEagerly() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Class<?>> classes = Arrays.asList(String.class, null);

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.get(1L, null, classes)).getMessage().contains("joinEntityClasses"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.getOrNull(1L, null, classes)).getMessage().contains("joinEntityClasses"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), null, classes)).getMessage().contains("joinEntityClasses"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), null, classes, 2)).getMessage().contains("joinEntityClasses"));

        verify(dao, never()).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testEmptyIdsShortCircuitAndDuplicateJoinClassesDeduplicated() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);

        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), String.class, 2));
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), List.of(String.class, Integer.class), 2));
            assertEquals(List.of(), dao.batchGet(List.of(), List.of("name"), true, 2));
        }
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of("name"), String.class, 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of("name"), (Class<?>) null, 2));
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());

        final TestEntity entity = new TestEntity();
        final List<Class<?>> dupClasses = List.of(String.class, Integer.class, String.class);
        when(dao.getOrNull(1L, (Collection<String>) null)).thenReturn(entity);
        doReturn(List.of(entity)).when(dao).batchGet(List.of(1L), (Collection<String>) null, 2);
        doNothing().when(dao).loadJoinEntities(eq(entity), ArgumentMatchers.<Class<?>> any());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), ArgumentMatchers.<Class<?>> any());

        assertSame(entity, dao.getOrNull(1L, null, dupClasses));
        assertEquals(1, dao.batchGet(List.of(1L), null, dupClasses, 2).size());
        verify(dao, times(1)).loadJoinEntities(entity, String.class);
        verify(dao, times(1)).loadJoinEntities(entity, Integer.class);
        verify(dao, times(1)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(String.class));
        verify(dao, times(1)).loadJoinEntities(ArgumentMatchers.<Collection<TestEntity>> any(), eq(Integer.class));
    }

    // Empty ids still validate explicit source-selection join metadata and blank names without running SQL.
    @Test
    public void testEmptyIdsStillRejectInvalidJoinMetadata() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class, Mockito.CALLS_REAL_METHODS);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");

        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            joinInfo.when(
                    () -> JoinInfo.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenThrow(invalid);
            joinInfo.when(() -> JoinInfo.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenThrow(invalid);

            for (final List<Long> ids : Arrays.<List<Long>> asList(null, List.of())) {
                assertSame(invalid, assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), String.class, 2)));
                assertSame(invalid, assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), List.of(String.class), 2)));
                assertSame(invalid, assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), true, 2)));
                assertSame(invalid, assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, List.of("name"), String.class)));

                // No join metadata is needed without a source selection, or without join entities to load.
                assertEquals(List.of(), dao.batchGet(ids, null, String.class, 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of(), List.of(String.class), 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of("name"), List.<Class<?>> of(), 2));
                assertEquals(List.of(), dao.batchGet(ids, List.of("name"), false, 2));
            }
        }

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), Arrays.asList("name", " "), String.class, 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), Arrays.asList("name", null), true));
        verify(dao, never()).batchGet(ArgumentMatchers.<Collection<Long>> any(), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchGet_ChecksCrudReadOpsOnEmptyIds() {
        final OnlyCrudJoinHelper helper = Mockito.mock(OnlyCrudJoinHelper.class, Mockito.CALLS_REAL_METHODS);
        doReturn(OnlyCrudJoinHelper.class).when(helper).targetDaoInterface();
        doReturn(TestEntity.class).when(helper).targetEntityClass();
        doReturn("test_entity").when(helper).targetTableName();

        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), String.class));
        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), null, List.of(String.class)));
        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), false));
    }
}
