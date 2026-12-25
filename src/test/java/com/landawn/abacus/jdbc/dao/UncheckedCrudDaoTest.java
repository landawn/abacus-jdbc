package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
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
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Entity;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

public class UncheckedCrudDaoTest extends TestBase {

    // ==================== ID Helpers ====================

    @Test
    public void testIdExtractor() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertNull(dao.idExtractor());
    }

    @Test
    public void testGenerateId_UnsupportedOperation() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, dao::generateId);
        assertEquals("ID generation is not supported by default", e.getMessage());
    }

    // ==================== Insert ====================

    @Test
    public void testBatchInsert_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(1L);

        when(dao.batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities));
        verify(dao).batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchInsert_WithPropNames_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(1L);
        final List<String> props = List.of("name");

        when(dao.batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities, props));
        verify(dao).batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchInsert_NamedInsertUsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(5L);

        when(dao.batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert("insertUser", entities));
        verify(dao).batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Read (get / batchGet / count / notExists) ====================

    @Test
    public void testGet_WrapsEntityInOptional() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();

        when(dao.getOrNull(12L)).thenReturn(entity);

        final Optional<TestEntity> result = dao.get(12L);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).getOrNull(12L);
    }

    @Test
    public void testGet_WithSelectPropNamesWrapsEntityInOptional() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();

        when(dao.getOrNull(15L, List.of("name"))).thenReturn(entity);

        final Optional<TestEntity> result = dao.get(15L, List.of("name"));

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
    }

    @Test
    public void testBatchGet_UsesDefaultSelectionAndBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(3L, 4L);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null);
        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids));
        assertEquals(entities, dao.batchGet(ids, (Collection<String>) null));
    }

    @Test
    public void testBatchGet_WithBatchSize_UsesNullSelectProps() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L, 2L);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null, 500);

        assertEquals(entities, dao.batchGet(ids, 500));
        verify(dao).batchGet(ids, (Collection<String>) null, 500);
    }

    @Test
    public void testBatchGet_WithSelectPropsOnly_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("id", "name");

        Mockito.doReturn(entities).when(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, props));
        verify(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testCountByIds_RejectsOverflowAcrossBatches() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = LongStream.rangeClosed(0, JdbcUtil.DEFAULT_BATCH_SIZE).boxed().toList();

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

    @Test
    public void testBatchGetAndCount_CompositeMapIdsWithTrailingNull_NotRejectedByChunking() {
        final CompositeIdUncheckedCrudDao dao = Mockito.mock(CompositeIdUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(1);

        final List<Object> ids = Arrays.asList(Map.of("orderId", 1L, "lineNum", 1), null);
        assertEquals(List.of(), dao.batchGet(ids, null, 1));
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));

        final List<Object> manyIds = new ArrayList<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(Map.of("orderId", (long) i, "lineNum", i));
        }
        manyIds.add(null);

        assertEquals(1, dao.count(manyIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testNotExists_DelegatesToExists() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.exists(5L)).thenReturn(false);
        assertTrue(dao.notExists(5L));

        when(dao.exists(5L)).thenReturn(true);
        assertFalse(dao.notExists(5L));
    }

    // ==================== Update ====================

    @Test
    void singlePropertyUpdatePreservesNullValuesAndValidatesItsArguments() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final Map<String, Object> updates = Collections.singletonMap("name", null);
        when(dao.update(updates, 7L)).thenReturn(1);

        assertEquals(1, dao.update("name", null, 7L));
        verify(dao).update(updates, 7L);
        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "value", 7L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "value", (Long) null));
    }

    @Test
    public void testBatchUpdate_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities));
        verify(dao).batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpdate_WithPropNames_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("name");

        when(dao.batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities, props));
        verify(dao).batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Upsert & BatchUpsert ====================

    @Test
    public void testUpsert_SingleArg_DelegatesToUpsertWithIdPropNames() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());

        assertSame(entity, dao.upsert(entity));
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());
    }

    @Test
    public void testUpsert_WithUniquePropNames_BuildsCondAndDelegates() {
        final IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdentifiedEntity entity = new IdentifiedEntity();
        entity.setName("Alice");

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));

        final IdentifiedEntity result = dao.upsert(entity, List.of("name"));

        assertSame(entity, result);
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testUpsert_InsertPath_WhenEntityNotFound() {
        final IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdentifiedEntity entity = new IdentifiedEntity();
        entity.setId(5L);
        entity.setName("new");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.empty());

        final IdentifiedEntity result = dao.upsert(entity, Mockito.mock(Condition.class));

        assertSame(entity, result);
        verify(dao).insert(entity);
    }

    @Test
    public void testUpsert_UpdatePath_IgnoresId() {
        final IdentifiedUncheckedCrudDao dao = Mockito.mock(IdentifiedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdentifiedEntity entity = new IdentifiedEntity();
        entity.setId(100L);
        entity.setName("updated");
        final IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("original");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.of(dbEntity));
        when(dao.update(dbEntity)).thenReturn(1);

        final IdentifiedEntity result = dao.upsert(entity, Mockito.mock(Condition.class));

        assertSame(dbEntity, result);
        assertEquals(1L, dbEntity.getId());
        assertEquals("updated", dbEntity.getName());
    }

    @Test
    public void testUpsert_UpdatePath_NoIdField_CopiesAllFields() {
        final NoIdUncheckedCrudDao dao = Mockito.mock(NoIdUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final NoIdEntity entity = new NoIdEntity();
        entity.setName("updated");
        final NoIdEntity dbEntity = new NoIdEntity();
        dbEntity.setName("original");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.of(dbEntity));
        when(dao.update(dbEntity)).thenReturn(1);

        final NoIdEntity result = dao.upsert(entity, Mockito.mock(Condition.class));

        assertSame(dbEntity, result);
        assertEquals("updated", dbEntity.getName());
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

    @Test
    public void testBatchUpsert_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<TestEntity> result = List.of(new TestEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_EmptyEntities() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), 2).size());
    }

    @Test
    public void testBatchUpsert_NonEmpty_DelegatesToFullSignature() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        final List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));

        assertEquals(result, dao.batchUpsert(entities, 2));
        verify(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_WithUniquePropNames_UsesDefaultBatchSize() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        final List<String> uniqueProps = List.of("name");
        final List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities, uniqueProps));
        verify(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_FullSig_EmptyEntities_ReturnsEmpty() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), List.of("name"), 5).size());
    }

    @Test
    public void testBatchUpsert_FullSig_ValidationErrors() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("nonExistent"), 5));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("id", "nonExistent"), 5));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("name"), 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of(), 5));
    }

    @Test
    public void testBatchUpsert_ValidatesEntitiesBeforeLaterArguments() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = Arrays.asList((IdAnnotatedEntity) null);
        final String expected = "The first element in the specified collection 'entities' cannot be null";

        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, 0)).getMessage());
        assertEquals("'matchPropNames' cannot be null or empty",
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of(), 0)).getMessage());

        final List<IdAnnotatedEntity> withNullLater = Arrays.asList(new IdAnnotatedEntity(), null);
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, List.of("name"), 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullLater, 2));
    }

    @Test
    public void testBatchUpsert_FullSig_SingleUniqueProp_InsertOnly() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());
        when(dao.batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(List.of(1L));

        final List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("name"), 2);

        assertEquals(1, result.size());
        assertSame(entity, result.get(0));
        verify(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_FullSig_SingleUniqueProp_UpdateOnly() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(10L);
        dbEntity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(dbEntity));
        when(dao.batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(1);

        final List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_FullSig_MultiUniqueProp_InsertOnly() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());
        when(dao.batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(List.of(1L));

        final List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("id", "name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_FullSig_MultiUniqueProp_UpdateOnly() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("Alice");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("Alice");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(dbEntity));
        when(dao.batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2))).thenReturn(1);

        final List<IdAnnotatedEntity> result = dao.batchUpsert(List.of(entity), List.of("id", "name"), 2);

        assertEquals(1, result.size());
        verify(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_InsertOnly_ExceedsBatchSize_UsesTransaction() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        final IdAnnotatedEntity e1 = new IdAnnotatedEntity();
        e1.setId(1L);
        e1.setName("Alice");
        final IdAnnotatedEntity e2 = new IdAnnotatedEntity();
        e2.setId(2L);
        e2.setName("Bob");
        final IdAnnotatedEntity e3 = new IdAnnotatedEntity();
        e3.setId(3L);
        e3.setName("Carol");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of());

        final RuntimeException sentinel = new RuntimeException("dataSource() invoked - transaction branch taken");
        when(dao.dataSource()).thenThrow(sentinel);

        final RuntimeException thrown = assertThrows(RuntimeException.class, () -> dao.batchUpsert(List.of(e1, e2, e3), List.of("name"), 2));

        assertSame(sentinel, thrown);
        verify(dao).dataSource();
    }

    @Test
    public void testBatchUpsert_UpdateOnly_ExceedsBatchSize_UsesTransaction() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        final IdAnnotatedEntity e1 = new IdAnnotatedEntity();
        e1.setId(1L);
        e1.setName("Alice");
        final IdAnnotatedEntity e2 = new IdAnnotatedEntity();
        e2.setId(2L);
        e2.setName("Bob");
        final IdAnnotatedEntity e3 = new IdAnnotatedEntity();
        e3.setId(3L);
        e3.setName("Carol");

        final IdAnnotatedEntity db1 = new IdAnnotatedEntity();
        db1.setId(1L);
        db1.setName("Alice");
        final IdAnnotatedEntity db2 = new IdAnnotatedEntity();
        db2.setId(2L);
        db2.setName("Bob");
        final IdAnnotatedEntity db3 = new IdAnnotatedEntity();
        db3.setId(3L);
        db3.setName("Carol");

        when(dao.list(ArgumentMatchers.any(Condition.class))).thenReturn(List.of(db1, db2), List.of(db3));

        final RuntimeException sentinel = new RuntimeException("dataSource() invoked - transaction branch taken");
        when(dao.dataSource()).thenThrow(sentinel);

        final RuntimeException thrown = assertThrows(RuntimeException.class, () -> dao.batchUpsert(List.of(e1, e2, e3), List.of("name"), 2));

        assertSame(sentinel, thrown);
        verify(dao).dataSource();
    }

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

        final SQLException primary = new SQLException("primary batch-insert failure");
        Mockito.doAnswer(invocation -> {
            throw primary;
        }).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.batchUpsert(entities, List.of("name"), 10));

        assertSame(primary, thrown.getCause(), "the primary batch failure must be the cause of the unchecked wrapper");
        assertEquals(1, primary.getSuppressed().length, "the rollback failure should stay attached to the primary failure as suppressed");
        assertEquals("rollback failed", primary.getSuppressed()[0].getCause().getMessage());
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
            verify(tran, never()).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

    @Test
    public void testUpsert_MultiRowUpdateThrowsDuplicateResultException() {
        final Condition idCond = Filters.eq("id", 1L);
        final Condition nameCond = Filters.eq("name", "A");

        // Unchecked CrudDao with non-null ID: crud.update(row) > 1 -> DuplicateResultException.
        final IdAnnotatedUncheckedCrudDao uncheckedCrud = mock(IdAnnotatedUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedCrud).dataSource();
        doReturn(IdAnnotatedEntity.class).when(uncheckedCrud).targetEntityClass();
        final IdAnnotatedEntity existingId = new IdAnnotatedEntity();
        existingId.setId(1L);
        existingId.setName("old");
        doReturn(Optional.of(existingId)).when(uncheckedCrud).findOnlyOne(any(Condition.class));
        doReturn(2).when(uncheckedCrud).update(any(IdAnnotatedEntity.class));

        final IdAnnotatedEntity inputId = new IdAnnotatedEntity();
        inputId.setId(1L);
        inputId.setName("new");
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(inputId, idCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(inputId));
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(inputId, List.of("id")));

        // Unchecked CrudDao on ids.isEmpty() branch: crud.update(row) > 1 -> DuplicateResultException.
        final NoIdUncheckedCrudDao noIdUncheckedCrud = mock(NoIdUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(noIdUncheckedCrud).dataSource();
        doReturn(NoIdEntity.class).when(noIdUncheckedCrud).targetEntityClass();
        final NoIdEntity existingNoId = new NoIdEntity();
        existingNoId.setName("old");
        doReturn(Optional.of(existingNoId)).when(noIdUncheckedCrud).findOnlyOne(nameCond);
        doReturn(2).when(noIdUncheckedCrud).update(any(NoIdEntity.class));

        final NoIdEntity inputNoId = new NoIdEntity();
        inputNoId.setName("new");
        assertThrows(DuplicateResultException.class, () -> noIdUncheckedCrud.upsert(inputNoId, nameCond));
    }

    // ==================== Refresh & BatchRefresh ====================

    @Test
    public void testRefresh_NullEntity() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.refresh(null));
    }

    @Test
    public void testRefresh_SingleArg_DelegatesToRefreshWithProps() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        Mockito.doReturn(true).when(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());

        assertTrue(dao.refresh(entity));
        verify(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.anyCollection());
    }

    @Test
    public void testRefresh_NotFound() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(null);

        assertFalse(dao.refresh(entity, List.of("name")));
    }

    @Test
    public void testRefresh_WithPropNames_Found() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(3L);
        dbEntity.setName("fresh");

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testRefresh_WithPropNames_CopiesNullDatabaseValue() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertNull(entity.getName());
    }

    @Test
    public void testBatchRefresh_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities));
        verify(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_WithPropNames_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("name");

        Mockito.doReturn(1).when(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities, props));
        verify(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_EmptyEntities() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), 5));
        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 5));
    }

    @Test
    public void testBatchRefresh_WithBatchSize_NonEmpty_Delegates() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(5));

        assertEquals(1, dao.batchRefresh(entities, 5));
        verify(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.anyCollection(), ArgumentMatchers.eq(5));
    }

    @Test
    public void testBatchRefresh_FullSig_DbEntitiesEmpty_ReturnsZero() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(0, dao.batchRefresh(List.of(entity), List.of("name"), 5));
    }

    @Test
    public void testBatchRefresh_FullSig_NonEmpty_RefreshesEntities() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("fresh");

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 5));
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testBatchRefresh_FullSig_CopiesNullDatabaseValue() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 5));
        assertNull(entity.getName());
    }

    // ==================== Delete ====================

    @Test
    public void testBatchDelete_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchDelete(entities));
        verify(dao).batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDeleteByIds_UsesDefaultBatchSize() {
        final TestUncheckedCrudDao dao = Mockito.mock(TestUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L, 2L);

        when(dao.batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(2);

        assertEquals(2, dao.batchDeleteByIds(ids));
        verify(dao).batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Checked SQL Failure Propagation ====================

    /** A DAO extension can propagate a checked SQL failure even across a method that narrows its throws clause. */
    @Nested
    class CheckedSqlFailurePropagationTests {
        private final SqlFailureRow row = new SqlFailureRow();
        private final SQLException failure = new SQLException("delegate failed", "40001");
        private final Answer<Object> failDelegate = invocation -> {
            throw failure;
        };

        @ParameterizedTest(name = "CRUD = {0}")
        @ValueSource(booleans = { true, false })
        void upsert_condition_propagatesLookupFailureWithoutInserting(final boolean crud) {
            final UncheckedDao<SqlFailureRow, ?> dao = crud ? mock(SqlFailureCrud.class, CALLS_REAL_METHODS) : mock(SqlFailurePlain.class, CALLS_REAL_METHODS);
            final Condition condition = Filters.eq("id", row.id);
            doReturn(mock(DataSource.class)).when(dao).dataSource();
            doAnswer(failDelegate).when(dao).findOnlyOne(condition);

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row, condition)).getCause());
            verify(dao, never()).save(row);
            if (dao instanceof final SqlFailureCrud withId) {
                verify(withId, never()).insert(row);
            }
        }

        @ParameterizedTest(name = "CRUD = {0}")
        @ValueSource(booleans = { true, false })
        void upsert_matchProperties_restoresOuterMatchContextAfterDelegateFailure(final boolean crud) throws SQLException {
            final UncheckedDao<SqlFailureRow, ?> dao = crud ? mock(SqlFailureCrud.class, CALLS_REAL_METHODS) : mock(SqlFailurePlain.class, CALLS_REAL_METHODS);
            final Condition outer = Filters.eq("id", row.id);
            doReturn(SqlFailureRow.class).when(dao).targetEntityClass();
            doAnswer(invocation -> {
                final Condition inner = invocation.getArgument(1);
                assertEquals(Set.of("name"), DaoUtil.upsertMatchPropNames(dao, inner));
                assertEquals(List.of("id"), DaoUtil.upsertMatchPropNames(dao, outer));
                throw failure;
            }).when(dao).upsert(same(row), any(Condition.class));

            DaoUtil.withUpsertMatchPropNames(dao, outer, List.of("id"), () -> {
                assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row, List.of("name"))).getCause());
                assertEquals(List.of("id"), DaoUtil.upsertMatchPropNames(dao, outer));
                return null;
            });
            assertNull(DaoUtil.upsertMatchPropNames(dao, outer));
        }

        @Test
        void upsert_inferredId_preservesCheckedDelegateFailure() {
            final SqlFailureCrud dao = mock(SqlFailureCrud.class, CALLS_REAL_METHODS);
            doAnswer(failDelegate).when(dao).upsert(row, List.of("id"));

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row)).getCause());
        }

        @Test
        void batchUpsert_inferredId_forwardsBatchSizeAndPreservesCheckedDelegateFailure() {
            final SqlFailureCrud dao = mock(SqlFailureCrud.class, CALLS_REAL_METHODS);
            final List<SqlFailureRow> rows = List.of(row);
            doAnswer(failDelegate).when(dao).batchUpsert(rows, List.of("id"), 3);

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.batchUpsert(rows, 3)).getCause());
        }

        @Test
        void refresh_defaultSelection_preservesCheckedDelegateFailure() {
            final SqlFailureCrud dao = mock(SqlFailureCrud.class, CALLS_REAL_METHODS);
            doAnswer(failDelegate).when(dao).refresh(same(row), anyCollection());

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.refresh(row)).getCause());
        }

        @Test
        void batchRefresh_defaultSelection_forwardsBatchSizeAndPreservesCheckedDelegateFailure() {
            final SqlFailureCrud dao = mock(SqlFailureCrud.class, CALLS_REAL_METHODS);
            final List<SqlFailureRow> rows = List.of(row);
            doAnswer(failDelegate).when(dao).batchRefresh(eq(rows), anyCollection(), eq(3));

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.batchRefresh(rows, 3)).getCause());
        }
    }

    // ==================== BatchUpsert Integration (H2) ====================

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

            final List<BatchUpsertUser> result = dao.batchUpsert(List.of(firstUpdate, secondUpdate, lastUpdate), List.of("id"), 2);

            assertEquals(3, result.size());
            assertEquals(List.of(1L, 2L, 1L), result.stream().map(BatchUpsertUser::getId).toList());
            assertEquals("last-update", dao.getOrNull(1L).getName());
            assertEquals("second-update", dao.getOrNull(2L).getName());
        }
    }

    // ==================== Shared Helpers & Fixtures ====================

    private static DataSource transactionDataSource() {
        try {
            final Connection connection = Mockito.mock(Connection.class);
            Mockito.when(connection.getAutoCommit()).thenReturn(true);
            Mockito.when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

            final DataSource dataSource = Mockito.mock(DataSource.class);
            Mockito.when(dataSource.getConnection()).thenReturn(connection);

            return dataSource;
        } catch (final SQLException e) {
            throw new IllegalStateException(e);
        }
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

    static final class NoIdEntity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface NoIdUncheckedCrudDao extends UncheckedCrudDao<NoIdEntity, Long, NoIdUncheckedCrudDao> {
    }

    @Entity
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

    private interface SqlFailurePlain extends UncheckedDao<SqlFailureRow, SqlFailurePlain> {
    }

    private interface SqlFailureCrud extends UncheckedCrudDao<SqlFailureRow, Long, SqlFailureCrud> {
    }

    public static final class SqlFailureRow {
        @Id
        public Long id = 5L;
        public String name = "first";
    }
}
