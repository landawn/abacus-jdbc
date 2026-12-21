package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

public class UncheckedCrudDaoTest extends TestBase {

    @Test
    void singlePropertyUpdatePreservesNullValuesAndValidatesItsArguments() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final Map<String, Object> updates = java.util.Collections.singletonMap("name", null);
        when(dao.update(updates, 7L)).thenReturn(1);

        assertEquals(1, dao.update("name", null, 7L));
        verify(dao).update(updates, 7L);
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "value", 7L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "value", (Long) null));
    }

    @Test
    public void testBatchUpsert_ValidatesEntitiesBeforeLaterArguments() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = Arrays.asList((IdAnnotatedEntity) null);
        final String expected = "The first element in the specified collection 'entities' cannot be null";

        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, 0)).getMessage());
        // F027: BatchUpsert.execute validates matchPropNames and batchSize before copying/scanning entities.
        assertEquals("'matchPropNames' cannot be null or empty",
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of(), 0)).getMessage());

        final List<IdAnnotatedEntity> withNullLater = Arrays.asList(new IdAnnotatedEntity(), null);
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, List.of("name"), 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullLater, 2));
    }

    interface TestUncheckedCrudDao extends UncheckedCrudDao<TestEntity, Long, TestUncheckedCrudDao> {
    }

    static final class TestEntity {
    }

    interface IdentifiedUncheckedCrudDao extends UncheckedCrudDao<IdentifiedEntity, Long, IdentifiedUncheckedCrudDao> {
    }

    interface IdAnnotatedUncheckedCrudDao extends UncheckedCrudDao<IdAnnotatedEntity, Long, IdAnnotatedUncheckedCrudDao> {
    }

    static final class IdAnnotatedEntity {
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

    static final class IdentifiedEntity {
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

    @Test
    public void testGenerateId_UnsupportedOperation() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, dao::generateId);
        assertEquals("ID generation is not supported by default", e.getMessage());
    }

    @Test
    public void testBatchInsert_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(1L);

        when(dao.batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities));
        verify(dao).batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testGet_WrapsEntityInOptional() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(12L)).thenReturn(entity);

        Optional<TestEntity> result = dao.get(12L);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).getOrNull(12L);
    }

    @Test
    public void testBatchGet_UsesDefaultSelectionAndBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(3L, 4L);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null);
        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids));
        assertEquals(entities, dao.batchGet(ids, (java.util.Collection<String>) null));
    }

    @Test
    public void testCountByIds_RejectsOverflowAcrossBatches() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = java.util.stream.LongStream.rangeClosed(0, JdbcUtil.DEFAULT_BATCH_SIZE).boxed().toList();

        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(Integer.MAX_VALUE, 1);

        assertThrows(ArithmeticException.class, () -> dao.count(ids));
    }

    @Test
    public void testBatchGetAndCountAllowNullAsFirstSingleColumnId() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = Arrays.asList(null, 1L);
        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(1);

        assertEquals(List.of(), dao.batchGet(ids, null, 10));
        assertEquals(1, dao.count(ids));
    }

    interface CompositeIdUncheckedCrudDao extends UncheckedCrudDao<CompositeIdEntity, Object, CompositeIdUncheckedCrudDao> {
    }

    static final class CompositeIdEntity {
        @Id
        private Long orderId;
        @Id
        private Integer lineNum;

        public Long getOrderId() {
            return orderId;
        }

        public void setOrderId(final Long orderId) {
            this.orderId = orderId;
        }

        public Integer getLineNum() {
            return lineNum;
        }

        public void setLineNum(final Integer lineNum) {
            this.lineNum = lineNum;
        }
    }

    // A null composite (Map) id among non-null ids is ignored by the id condition; it must not be rejected as
    // "all null" just because de-duplication/chunking leaves it alone in the last chunk.
    @Test
    public void testBatchGetAndCount_CompositeMapIdsWithTrailingNull_NotRejectedByChunking() {
        final CompositeIdUncheckedCrudDao dao = Mockito.mock(CompositeIdUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(1);

        final List<Object> ids = Arrays.asList(java.util.Map.of("orderId", 1L, "lineNum", 1), null);
        assertEquals(List.of(), dao.batchGet(ids, null, 1));
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));

        final List<Object> manyIds = new java.util.ArrayList<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(java.util.Map.of("orderId", (long) i, "lineNum", i));
        }
        manyIds.add(null);

        assertEquals(1, dao.count(manyIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchInsert_NamedInsertUsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(5L);

        when(dao.batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert("insertUser", entities));
        verify(dao).batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testGet_WithSelectPropNamesWrapsEntityInOptional() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(15L, List.of("name"))).thenReturn(entity);

        Optional<TestEntity> result = dao.get(15L, List.of("name"));

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
    }

    @Test
    public void testUpsert_UpdatePath_IgnoresId() {
        IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdentifiedEntity entity = new IdentifiedEntity();
        entity.setId(100L);
        entity.setName("updated");
        IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("original");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.of(dbEntity));
        when(dao.update(dbEntity)).thenReturn(1);

        IdentifiedEntity result = dao.upsert(entity, Mockito.mock(com.landawn.abacus.query.condition.Condition.class));

        assertSame(dbEntity, result);
        assertEquals(1L, dbEntity.getId());
        assertEquals("updated", dbEntity.getName());
    }

    @Test
    public void testBatchUpsert_EmptyEntities() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), 2).size());
    }

    @Test
    public void testUpsert_InsertPath_WhenEntityNotFound() {
        IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdentifiedEntity entity = new IdentifiedEntity();
        entity.setId(5L);
        entity.setName("new");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.empty());

        IdentifiedEntity result = dao.upsert(entity, Mockito.mock(com.landawn.abacus.query.condition.Condition.class));

        assertSame(entity, result);
        verify(dao).insert(entity);
    }

    @Test
    public void testIdExtractor() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertNull(dao.idExtractor());
    }

    @Test
    public void testBatchInsert_WithPropNames_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(1L);
        List<String> props = List.of("name");

        when(dao.batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities, props));
        verify(dao).batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchGet_WithBatchSize_UsesNullSelectProps() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null, 500);

        assertEquals(entities, dao.batchGet(ids, 500));
        verify(dao).batchGet(ids, (java.util.Collection<String>) null, 500);
    }

    @Test
    public void testBatchGet_WithSelectPropsOnly_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("id", "name");

        Mockito.doReturn(entities).when(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, props));
        verify(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testUpdateById_SinglePropRejectsInvalidArguments() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "Alice", (Long) null));
    }

    @Test
    public void testBatchUpdate_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities));
        verify(dao).batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpdate_WithPropNames_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("name");

        when(dao.batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities, props));
        verify(dao).batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<TestEntity> result = List.of(new TestEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities));
        verify(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_WithPropNames_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("name");

        Mockito.doReturn(1).when(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities, props));
        verify(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDelete_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchDelete(entities));
        verify(dao).batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDeleteByIds_UsesDefaultBatchSize() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);

        when(dao.batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(2);

        assertEquals(2, dao.batchDeleteByIds(ids));
        verify(dao).batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testNotExists_DelegatesToExists() {
        TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.exists(5L)).thenReturn(false);
        assertTrue(dao.notExists(5L));

        when(dao.exists(5L)).thenReturn(true);
        assertFalse(dao.notExists(5L));
    }

    @Test
    public void testUpsert_WithUniquePropNames_BuildsCondAndDelegates() {
        IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdentifiedEntity entity = new IdentifiedEntity();
        entity.setName("Alice");

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));

        IdentifiedEntity result = dao.upsert(entity, List.of("name"));

        assertSame(entity, result);
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchUpsert_WithoutBatchSize_UsesDefault() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(entities).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // upsert(entity) — single-arg variant uses the id property names from the class.
    @Test
    public void testUpsert_SingleArg_DelegatesToUpsertWithIdPropNames() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());

        assertSame(entity, dao.upsert(entity));
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());
    }

    // upsert(entity, cond) — entity class with no id triggers the empty-idPropNameList branch.
    static final class NoIdEntity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    interface NoIdUncheckedCrudDao extends UncheckedCrudDao<NoIdEntity, Long, NoIdUncheckedCrudDao> {
    }

    @Test
    public void testUpsert_UpdatePath_NoIdField_CopiesAllFields() {
        NoIdUncheckedCrudDao dao = Mockito.mock(NoIdUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        NoIdEntity entity = new NoIdEntity();
        entity.setName("updated");
        NoIdEntity dbEntity = new NoIdEntity();
        dbEntity.setName("original");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.of(dbEntity));
        when(dao.update(dbEntity)).thenReturn(1);

        NoIdEntity result = dao.upsert(entity, Mockito.mock(Condition.class));

        assertSame(dbEntity, result);
        assertEquals("updated", dbEntity.getName());
    }

    // batchUpsert(entities, batchSize) — non-empty path resolves id and delegates.
    @Test
    public void testBatchUpsert_NonEmpty_DelegatesToFullSignature() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));

        assertEquals(result, dao.batchUpsert(entities, 2));
        verify(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNames) — delegates with default batch size.
    @Test
    public void testBatchUpsert_WithUniquePropNames_UsesDefaultBatchSize() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        List<String> uniqueProps = List.of("name");
        List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities, uniqueProps));
        verify(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // batchUpsert with empty entities returns empty.
    @Test
    public void testBatchUpsert_FullSig_EmptyEntities_ReturnsEmpty() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), List.of("name"), 5).size());
    }

    // batchUpsert with unknown unique prop throws IllegalArgument.
    @Test
    public void testBatchUpsert_FullSig_UnknownUniqueProp_Throws() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("nonExistent"), 5));
    }

    @Test
    public void testBatchUpsert_FullSig_SecondPropUnknown_Throws() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("id", "nonExistent"), 5));
    }

    @Test
    public void testBatchUpsert_FullSig_NonPositiveBatchSize_Throws() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of("name"), 0));
    }

    @Test
    public void testBatchUpsert_FullSig_EmptyUniqueProps_Throws() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of(), 5));
    }

    // refresh variants validate input and short-circuit empty collections.
    @Test
    public void testRefresh_NullEntity() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.refresh(null));
    }

    @Test
    public void testRefresh_NotFound() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(null);

        assertFalse(dao.refresh(entity, List.of("name")));
    }

    @Test
    public void testBatchRefresh_EmptyEntities() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), 5));
    }

    @Test
    public void testBatchRefresh_WithPropNames_EmptyEntities() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 5));
    }

    // refresh(entity) — single-arg delegates to refresh(entity, propNamesToRefresh)
    @Test
    public void testRefresh_SingleArg_DelegatesToRefreshWithProps() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        Mockito.doReturn(true).when(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        assertTrue(dao.refresh(entity));
        verify(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());
    }

    // refresh(entity, propNamesToRefresh) — found branch (dbEntity != null)
    @Test
    public void testRefresh_WithPropNames_Found() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(3L);
        dbEntity.setName("fresh");

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testRefresh_WithPropNames_CopiesNullDatabaseValue() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertNull(entity.getName());
    }

    // batchRefresh(entities, batchSize) — non-empty delegates to batchRefresh with props
    @Test
    public void testBatchRefresh_WithBatchSize_NonEmpty_Delegates() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(5));

        assertEquals(1, dao.batchRefresh(entities, 5));
        verify(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(5));
    }

    // batchRefresh(entities, propNamesToRefresh, batchSize) — dbEntities empty
    @Test
    public void testBatchRefresh_FullSig_DbEntitiesEmpty_ReturnsZero() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        // batchRefresh queries batches directly via list(selectPropNames, condition) rather than batchGet.
        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(0, dao.batchRefresh(List.of(entity), List.of("name"), 5));
    }

    // batchRefresh(entities, propNamesToRefresh, batchSize) — non-empty refreshes entities
    @Test
    public void testBatchRefresh_FullSig_NonEmpty_RefreshesEntities() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("fresh");

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 5));
        assertEquals("fresh", entity.getName());
    }

    // A column that is now SQL NULL must overwrite the stale in-memory value (the default Beans.mergeInto keeps it).
    @Test
    public void testBatchRefresh_FullSig_CopiesNullDatabaseValue() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 5));
        assertNull(entity.getName());
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — single unique prop, insert only
    @Test
    public void testBatchUpsert_FullSig_SingleUniqueProp_InsertOnly() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());
        when(dao.batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(List.of(1L));

        List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("name"), 2);

        assertEquals(1, result.size());
        assertSame(entity, result.get(0));
        verify(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — single unique prop, update only
    @Test
    public void testBatchUpsert_FullSig_SingleUniqueProp_UpdateOnly() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(10L);
        dbEntity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(dbEntity));
        when(dao.batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(1);

        List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — multi unique prop, insert only
    @Test
    public void testBatchUpsert_FullSig_MultiUniqueProp_InsertOnly() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());
        when(dao.batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(List.of(1L));

        List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("id", "name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — multi unique prop, update only
    @Test
    public void testBatchUpsert_FullSig_MultiUniqueProp_UpdateOnly() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(dbEntity));
        when(dao.batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(1);

        List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("id", "name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — insert-only spanning multiple
    // sub-batches must run within a transaction (mirrors the fix already in CrudDao.batchUpsert).
    // Before the fix the dataSource()/beginTransaction branch was skipped for the insert-only
    // (and update-only) cases regardless of size, so a partial failure could not be rolled back.
    @Test
    public void testBatchUpsert_InsertOnly_ExceedsBatchSize_UsesTransaction() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        IdAnnotatedEntity e1 = new IdAnnotatedEntity();
        e1.setId(1L);
        e1.setName("Alice");
        IdAnnotatedEntity e2 = new IdAnnotatedEntity();
        e2.setId(2L);
        e2.setName("Bob");
        IdAnnotatedEntity e3 = new IdAnnotatedEntity();
        e3.setId(3L);
        e3.setName("Carol");

        // No existing rows -> all three entities go to the insert-only group; batchSize 2 -> 3 > 2.
        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());

        final RuntimeException sentinel = new RuntimeException("dataSource() invoked - transaction branch taken");
        when(dao.dataSource()).thenThrow(sentinel);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> dao.batchUpsert(List.of(e1, e2, e3), List.of("name"), 2));

        assertSame(sentinel, thrown);
        verify(dao).dataSource();
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — update-only spanning multiple
    // sub-batches must likewise run within a transaction.
    @Test
    public void testBatchUpsert_UpdateOnly_ExceedsBatchSize_UsesTransaction() {
        IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        IdAnnotatedEntity e1 = new IdAnnotatedEntity();
        e1.setId(1L);
        e1.setName("Alice");
        IdAnnotatedEntity e2 = new IdAnnotatedEntity();
        e2.setId(2L);
        e2.setName("Bob");
        IdAnnotatedEntity e3 = new IdAnnotatedEntity();
        e3.setId(3L);
        e3.setName("Carol");

        IdAnnotatedEntity db1 = new IdAnnotatedEntity();
        db1.setId(1L);
        db1.setName("Alice");
        IdAnnotatedEntity db2 = new IdAnnotatedEntity();
        db2.setId(2L);
        db2.setName("Bob");
        IdAnnotatedEntity db3 = new IdAnnotatedEntity();
        db3.setId(3L);
        db3.setName("Carol");

        // All three match existing rows -> update-only group; batchSize 2 -> 3 > 2.
        // batchUpsert splits the entities into sub-batches of batchSize and calls list(...) once
        // per sub-batch ([e1,e2] then [e3]), flat-mapping the results into an id-keyed map with a
        // throwing merger; return the matching rows per consecutive call so ids stay unique.
        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(db1, db2), List.of(db3));

        final RuntimeException sentinel = new RuntimeException("dataSource() invoked - transaction branch taken");
        when(dao.dataSource()).thenThrow(sentinel);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> dao.batchUpsert(List.of(e1, e2, e3), List.of("name"), 2));

        assertSame(sentinel, thrown);
        verify(dao).dataSource();
    }

    // Unchecked twin of CrudDaoTest.testBatchUpsert_FullSig_PreservesPrimaryFailureWhenRollbackFails: the SQLException of the
    // mixed insert+update path (thrown by CrudDao.super.batchUpsert with the rollback failure attached as suppressed) is
    // wrapped into UncheckedSQLException, so the primary failure is the cause, its suppressed list is kept intact (and copied
    // onto the wrapper by UncheckedException).
    @Test
    public void testBatchUpsert_FullSig_PreservesPrimaryFailureWhenRollbackFails() throws SQLException {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        final IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
        toUpdate.setId(1L);
        toUpdate.setName("existing");
        final IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
        toInsert.setId(2L);
        toInsert.setName("brandNew");
        final List<IdAnnotatedEntity> entities = List.of(toUpdate, toInsert);

        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("existing");

        // The classification query finds only the "existing" row -> one update + one insert -> transactional path.
        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
        Mockito.doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));

        final DataSource ds = Mockito.mock(DataSource.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        Mockito.doThrow(new SQLException("rollback failed")).when(conn).rollback();
        Mockito.doReturn(ds).when(dao).dataSource();

        // The unchecked batchInsert declares no SQLException, so a (sneaky) SQLException stands in for one escaping the
        // checked body that CrudDao.super.batchUpsert runs.
        final SQLException primary = new SQLException("primary batch-insert failure");
        Mockito.doAnswer(invocation -> {
            throw primary;
        }).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.batchUpsert(entities, List.of("name"), 10));

        assertSame(primary, thrown.getCause(), "the primary batch failure must be the cause of the unchecked wrapper");
        assertEquals(1, primary.getSuppressed().length, "the rollback failure should stay attached to the primary failure as suppressed");
        assertEquals("rollback failed", primary.getSuppressed()[0].getCause().getMessage());
        // UncheckedException(Throwable) copies the suppressed list of its cause, so the rollback failure is also visible on the wrapper.
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(primary.getSuppressed()[0], thrown.getSuppressed()[0]);
    }

    @Test
    public void testBatchUpsert_FullSig_IgnoresSelfSuppressionFromRollback() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
        toUpdate.setId(1L);
        toUpdate.setName("existing");
        final IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
        toInsert.setId(2L);
        toInsert.setName("new");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("existing");

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
        Mockito.doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final SqlTransaction tran = Mockito.mock(SqlTransaction.class);
        Mockito.doReturn(dataSource).when(dao).dataSource();

        final IllegalStateException primary = new IllegalStateException("same operation and rollback failure");
        Mockito.doThrow(primary).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());
        Mockito.doThrow(primary).when(tran).rollbackIfNotCommitted();

        final var columns = JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class);
        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class)).thenReturn(columns);
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

            final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> dao.batchUpsert(List.of(toUpdate, toInsert), List.of("name"), 10));

            assertSame(primary, thrown);
            assertEquals(0, thrown.getSuppressed().length);
        }
    }

    // Inserts and updates together run in one transaction scope (which participates in a Spring-managed transaction when there
    // is one): a failure is thrown as is (a SQLException wrapped into UncheckedSQLException) after the scope is completed. The IDs
    // batchInsert wrote are put back by batchInsert itself (registered with the transaction it runs in), not by batchUpsert.
    @Test
    public void testBatchUpsert_FullSig_FailureCompletesItsScopeAndLeavesIdRestoreToBatchInsert() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
        toUpdate.setId(1L);
        toUpdate.setName("existing");
        final IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
        toInsert.setId(2L);
        toInsert.setName("new");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("existing");

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
        Mockito.doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final SqlTransaction tran = Mockito.mock(SqlTransaction.class);
        Mockito.doReturn(dataSource).when(dao).dataSource();

        final SQLException primary = new SQLException("update failed after insert");
        Mockito.doAnswer(invocation -> {
            toInsert.setId(99L);
            return List.of(99L);
        }).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());
        Mockito.doAnswer(invocation -> {
            throw primary;
        }).when(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        final var columns = JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class);
        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class)).thenReturn(columns);
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> dao.batchUpsert(List.of(toUpdate, toInsert), List.of("name"), 10));

            assertSame(primary, thrown.getCause());
            assertEquals(0, primary.getSuppressed().length, "the mocked rollback did not fail, so nothing is suppressed");
            assertEquals(99L, toInsert.getId(), "the mocked batchInsert registered no restore");
            verify(tran, Mockito.never()).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    // ----- H2-backed entity/DAO for the real batchUpsert transaction-commit path -----
    @Table("ucd_batch_upsert_user")
    public static class BatchUpsertUser {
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

    public interface BatchUpsertUserDao extends UncheckedCrudDao<BatchUpsertUser, Long, BatchUpsertUserDao> {
    }

    /**
     * Real in-memory H2 coverage for {@link UncheckedCrudDao#batchUpsert(java.util.Collection, java.util.List, int)}'s
     * transactional branch ({@code tran.commit()} / {@code finally tran.rollbackIfNotCommitted()}). The mock-based
     * tests above stub {@code dataSource()} to throw a sentinel, so the actual commit / rollback statements never run;
     * here a genuine upsert mixing an insert and an update forces the {@code tran != null} branch and commits it.
     */
    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    @Tag("integration")
    public class BatchUpsertIntegration extends TestBase {

        private DataSource ds;
        private BatchUpsertUserDao dao;

        @BeforeAll
        public void initDb() throws SQLException {
            ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:ucd_batch_upsert_it;DB_CLOSE_DELAY=-1", "sa", "");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS ucd_batch_upsert_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }

            dao = JdbcUtil.createDao(BatchUpsertUserDao.class, ds);
        }

        @AfterAll
        public void dropDb() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS ucd_batch_upsert_user");
            }
        }

        @BeforeEach
        public void cleanTable() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("TRUNCATE TABLE ucd_batch_upsert_user");
            }
        }

        // A batchUpsert mixing an update (existing row) and an insert (new row) takes the transactional
        // branch and commits it; both rows must reflect the upserted values afterward.
        @Test
        public void testBatchUpsert_InsertAndUpdate_CommitsTransaction() {
            final BatchUpsertUser existing = new BatchUpsertUser();
            existing.setId(1L);
            existing.setName("old");
            dao.insert(existing);

            final BatchUpsertUser toUpdate = new BatchUpsertUser();
            toUpdate.setId(1L);
            toUpdate.setName("updated");
            final BatchUpsertUser toInsert = new BatchUpsertUser();
            toInsert.setId(2L);
            toInsert.setName("inserted");

            final List<BatchUpsertUser> result = dao.batchUpsert(List.of(toUpdate, toInsert));

            assertEquals(2, result.size());
            assertEquals(1L, result.get(0).getId(), "updated and inserted results must retain input order");
            assertEquals(2L, result.get(1).getId(), "updated and inserted results must retain input order");

            final BatchUpsertUser reloaded1 = dao.getOrNull(1L);
            final BatchUpsertUser reloaded2 = dao.getOrNull(2L);
            assertNotNull(reloaded1);
            assertNotNull(reloaded2);
            assertEquals("updated", reloaded1.getName());
            assertEquals("inserted", reloaded2.getName());
        }

        @Test
        public void testBatchUpsert_NullSingleMatchProperty_MatchesExistingRow() {
            final BatchUpsertUser existing = new BatchUpsertUser();
            existing.setId(1L);
            existing.setName(null);
            dao.insert(existing);

            final BatchUpsertUser candidate = new BatchUpsertUser();
            candidate.setId(2L);
            candidate.setName(null);

            final List<BatchUpsertUser> result = dao.batchUpsert(List.of(candidate), List.of("name"), 10);

            assertEquals(1, result.size());
            assertEquals(1L, result.get(0).getId(), "the null match key must select the existing row");
            assertNotNull(dao.getOrNull(1L));
            assertNull(dao.getOrNull(2L), "a null key must not fall through to the insert path");
        }

        @Test
        public void testBatchUpsert_DuplicateLookupKeyAcrossBatches_IsQueriedOnce() {
            final BatchUpsertUser existing1 = new BatchUpsertUser();
            existing1.setId(1L);
            existing1.setName("old-1");
            dao.insert(existing1);

            final BatchUpsertUser existing2 = new BatchUpsertUser();
            existing2.setId(2L);
            existing2.setName("old-2");
            dao.insert(existing2);

            final BatchUpsertUser firstUpdate = new BatchUpsertUser();
            firstUpdate.setId(1L);
            firstUpdate.setName("first-update");
            final BatchUpsertUser secondUpdate = new BatchUpsertUser();
            secondUpdate.setId(2L);
            secondUpdate.setName("second-update");
            final BatchUpsertUser lastUpdate = new BatchUpsertUser();
            lastUpdate.setId(1L);
            lastUpdate.setName("last-update");

            // With a batch size of two, the duplicate key 1 used to be queried in both [1, 2]
            // and [1]. Building the result map then failed with a false duplicate-row error.
            final List<BatchUpsertUser> result = dao.batchUpsert(List.of(firstUpdate, secondUpdate, lastUpdate), List.of("id"), 2);

            assertEquals(3, result.size());
            assertEquals(List.of(1L, 2L, 1L), result.stream().map(BatchUpsertUser::getId).toList());
            assertEquals("last-update", dao.getOrNull(1L).getName());
            assertEquals("second-update", dao.getOrNull(2L).getName());
        }
    }

    /**
     * A data source for the DAO's {@code dataSource()}: upsert and batchUpsert ask whether a transaction is active on it (they
     * run their lookup and writes in one scope inside a transaction, and batchUpsert of several entities outside one too), and
     * its connections let such a scope begin and complete.
     */
    private static javax.sql.DataSource transactionDataSource() {
        try {
            final java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
            Mockito.when(connection.getAutoCommit()).thenReturn(true);
            Mockito.when(connection.getTransactionIsolation()).thenReturn(java.sql.Connection.TRANSACTION_READ_COMMITTED);

            final javax.sql.DataSource dataSource = Mockito.mock(javax.sql.DataSource.class);
            Mockito.when(dataSource.getConnection()).thenReturn(connection);

            return dataSource;
        } catch (final java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @com.landawn.abacus.annotation.Entity
    static final class ReadOnlyPropCrudEntity {
        @Id
        private Long id;
        private String name;
        private String email;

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

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }

        public String getDisplayLabel() {
            return id + ":" + name;
        }
    }

    interface ReadOnlyPropUncheckedCrudDao extends UncheckedCrudDao<ReadOnlyPropCrudEntity, Long, ReadOnlyPropUncheckedCrudDao> {
    }

    @Test
    public void testUpdateByIdAndUpsert_BlankPropRejectedAndReadOnlyPropIgnored() {
        final ReadOnlyPropUncheckedCrudDao dao = Mockito.mock(ReadOnlyPropUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "Alice", 1L));

        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Mockito.doReturn(ReadOnlyPropCrudEntity.class).when(dao).targetEntityClass();

        final ReadOnlyPropCrudEntity input = new ReadOnlyPropCrudEntity();
        input.setId(99L);
        input.setName("alice");
        input.setEmail("new@example.com");
        final ReadOnlyPropCrudEntity stored = new ReadOnlyPropCrudEntity();
        stored.setId(1L);
        stored.setName("original");
        stored.setEmail("old@example.com");

        when(dao.findOnlyOne(ArgumentMatchers.any(Condition.class))).thenReturn(Optional.of(stored));
        when(dao.update(stored)).thenReturn(1);

        assertSame(stored, dao.upsert(input, Mockito.mock(Condition.class)));
        assertEquals(1L, stored.getId());
        assertEquals("alice", stored.getName());
        assertEquals("new@example.com", stored.getEmail());

        final ReadOnlyPropCrudEntity batchStored = new ReadOnlyPropCrudEntity();
        batchStored.setId(1L);
        batchStored.setName("alice");
        batchStored.setEmail("old@example.com");
        Mockito.doReturn(List.of(batchStored)).when(dao).list(ArgumentMatchers.any(Condition.class));
        when(dao.batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(10))).thenReturn(1);

        final List<ReadOnlyPropCrudEntity> upserted = dao.batchUpsert(List.of(input), List.of("name"), 10);
        assertEquals(1, upserted.size());
        assertSame(batchStored, upserted.get(0));
        assertEquals(1L, batchStored.getId());
        assertEquals("alice", batchStored.getName());
        assertEquals("new@example.com", batchStored.getEmail());
    }
}
