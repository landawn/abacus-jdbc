package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

public class CrudDaoTest extends TestBase {

    @Test
    public void testAsyncSubmissionFailureIsImmediateButActionFailureIsDeferred() {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final RejectedExecutionException rejected = new RejectedExecutionException("executor stopped");
        final Executor rejectingExecutor = task -> {
            throw rejected;
        };
        final AtomicInteger executedActions = new AtomicInteger();
        when(dao.executor()).thenReturn(rejectingExecutor);

        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> dao.callAsync(d -> executedActions.incrementAndGet(), rejectingExecutor)));
        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> dao.runAsync(d -> executedActions.incrementAndGet(), rejectingExecutor)));
        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> dao.callAsync(d -> executedActions.incrementAndGet())));
        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> dao.runAsync(d -> executedActions.incrementAndGet())));
        assertEquals(0, executedActions.get());

        final SQLException sqlFailure = new SQLException("action failed");
        final var call = dao.callAsync(d -> {
            throw sqlFailure;
        }, Runnable::run);
        final var run = dao.runAsync(d -> {
            throw sqlFailure;
        }, Runnable::run);
        assertSame(sqlFailure, assertThrows(ExecutionException.class, call::get).getCause());
        assertSame(sqlFailure, assertThrows(ExecutionException.class, run::get).getCause());
    }

    interface TestCrudDao extends CrudDao<TestEntity, Long, TestCrudDao> {
    }

    static final class TestEntity {
    }

    interface IdentifiedCrudDao extends CrudDao<IdentifiedEntity, Long, IdentifiedCrudDao> {
    }

    interface IdAnnotatedCrudDao extends CrudDao<IdAnnotatedEntity, Long, IdAnnotatedCrudDao> {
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
    public void testIdExtractor() {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertNull(dao.idExtractor());
    }

    @Test
    public void testGenerateId_UnsupportedOperation() {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, dao::generateId);
        assertEquals("ID generation is not supported by default", e.getMessage());
    }

    @Test
    public void testBatchInsert_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(1L);

        when(dao.batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities));
        verify(dao).batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testGet_WrapsEntityInOptional() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(9L)).thenReturn(entity);

        Optional<TestEntity> result = dao.get(9L);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).getOrNull(9L);
    }

    @Test
    public void testBatchGet_UsesDefaultSelectionAndBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null);
        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids));
        assertEquals(entities, dao.batchGet(ids, (java.util.Collection<String>) null));
    }

    @Test
    public void testCountByIds_RejectsOverflowAcrossBatches() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = java.util.stream.LongStream.rangeClosed(0, JdbcUtil.DEFAULT_BATCH_SIZE).boxed().toList();

        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(Integer.MAX_VALUE, 1);

        assertThrows(ArithmeticException.class, () -> dao.count(ids));
    }

    @Test
    public void testBatchGetAndCountAllowNullAsFirstSingleColumnId() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = Arrays.asList(null, 1L);
        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
        when(dao.count(ArgumentMatchers.any(Condition.class))).thenReturn(1);

        assertEquals(List.of(), dao.batchGet(ids, null, 10));
        assertEquals(1, dao.count(ids));
    }

    interface CompositeIdCrudDao extends CrudDao<CompositeIdEntity, Object, CompositeIdCrudDao> {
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
    public void testBatchGetAndCount_CompositeMapIdsWithTrailingNull_NotRejectedByChunking() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testBatchInsert_NamedInsertUsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(3L);

        when(dao.batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert("insertUser", entities));
        verify(dao).batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testGet_WithSelectPropNamesWrapsEntityInOptional() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();

        when(dao.getOrNull(10L, List.of("name"))).thenReturn(entity);

        Optional<TestEntity> result = dao.get(10L, List.of("name"));

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
    }

    @Test
    public void testUpsert_UpdatePath_IgnoresId() throws SQLException {
        IdentifiedCrudDao dao = Mockito.mock(IdentifiedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testBatchUpsert_EmptyEntities() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), 2).size());
    }

    @Test
    public void testUpsert_InsertPath_WhenEntityNotFound() throws SQLException {
        IdentifiedCrudDao dao = Mockito.mock(IdentifiedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testBatchInsert_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<Long> ids = List.of(1L);
        List<String> props = List.of("name");

        when(dao.batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities, props));
        verify(dao).batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchGet_WithBatchSize_UsesNullSelectProps() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (java.util.Collection<String>) null, 500);

        assertEquals(entities, dao.batchGet(ids, 500));
        verify(dao).batchGet(ids, (java.util.Collection<String>) null, 500);
    }

    @Test
    public void testBatchGet_WithSelectPropsOnly_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("id", "name");

        Mockito.doReturn(entities).when(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, props));
        verify(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testUpdateById_SinglePropRejectsInvalidArguments() {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "Alice", (Long) null));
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

    interface ReadOnlyPropCrudDao extends CrudDao<ReadOnlyPropCrudEntity, Long, ReadOnlyPropCrudDao> {
    }

    @Test
    public void testUpsertAndBatchUpsert_IgnoreReadOnlyGetterProperty() throws SQLException {
        final ReadOnlyPropCrudDao dao = Mockito.mock(ReadOnlyPropCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testBatchUpdate_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities));
        verify(dao).batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpdate_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("name");

        when(dao.batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities, props));
        verify(dao).batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<TestEntity> result = List.of(new TestEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities));
        verify(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());
        List<String> props = List.of("name");

        Mockito.doReturn(1).when(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities, props));
        verify(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDelete_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchDelete(entities));
        verify(dao).batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDeleteByIds_UsesDefaultBatchSize() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<Long> ids = List.of(1L, 2L);

        when(dao.batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(2);

        assertEquals(2, dao.batchDeleteByIds(ids));
        verify(dao).batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testNotExists_DelegatesToExists() throws SQLException {
        TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.exists(5L)).thenReturn(false);
        assertTrue(dao.notExists(5L));

        when(dao.exists(5L)).thenReturn(true);
        assertFalse(dao.notExists(5L));
    }

    @Test
    public void testBatchUpsert_WithoutBatchSize_UsesDefault() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(entities).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // upsert(entity) — single-arg variant resolves idPropNames from class then delegates
    // (lines 1100-1108).
    @Test
    public void testUpsert_SingleArg_DelegatesToUpsertWithIdPropNames() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("X");

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());

        assertSame(entity, dao.upsert(entity));
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());
    }

    // upsert(entity, cond) — entity class with no @Id triggers the empty-idPropNameList branch
    // and copies all fields (lines 1142-1143).
    static final class NoIdEntity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    interface NoIdCrudDao extends CrudDao<NoIdEntity, Long, NoIdCrudDao> {
    }

    @Test
    public void testUpsert_UpdatePath_NoIdField_CopiesAllFields() throws SQLException {
        NoIdCrudDao dao = Mockito.mock(NoIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        NoIdEntity entity = new NoIdEntity();
        entity.setName("updated");
        NoIdEntity dbEntity = new NoIdEntity();
        dbEntity.setName("original");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.of(dbEntity));
        when(dao.update(dbEntity)).thenReturn(1);

        NoIdEntity result = dao.upsert(entity, Mockito.mock(com.landawn.abacus.query.condition.Condition.class));

        assertSame(dbEntity, result);
        assertEquals("updated", dbEntity.getName());
    }

    // batchUpsert(entities, batchSize) — non-empty path resolves id prop names and delegates
    // (lines 1196-1201).
    @Test
    public void testBatchUpsert_NonEmptyEntities_DelegatesToFullSignature() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));

        assertEquals(result, dao.batchUpsert(entities, 2));
        verify(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));
    }

    // batchUpsert(entities, uniquePropNamesForQuery) — delegates with default batch size
    // (line 1221).
    @Test
    public void testBatchUpsert_WithUniquePropNames_UsesDefaultBatchSize() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        List<String> uniqueProps = List.of("name");
        List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities, uniqueProps));
        verify(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — empty entities short-circuits
    // (line 1247).
    @Test
    public void testBatchUpsert_FullSig_EmptyEntities_ReturnsEmpty() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), List.of("name"), 5).size());
    }

    // batchUpsert(entities, uniquePropNamesForQuery, batchSize) — unknown property name throws
    // (lines 1258-1259).
    @Test
    public void testBatchUpsert_FullSig_UnknownUniqueProp_Throws() {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("nonExistent"), 5));
    }

    // batchUpsert validates batchSize must be positive.
    @Test
    public void testBatchUpsert_FullSig_NonPositiveBatchSize_Throws() {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of("name"), 0));
    }

    // batchUpsert validates uniquePropNamesForQuery must not be empty.
    @Test
    public void testBatchUpsert_FullSig_EmptyUniqueProps_Throws() {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of(), 5));
    }

    // BUG FIX: batchUpsert(entities, uniquePropNamesForQuery, batchSize) wraps mixed insert+update work
    // in its own transaction. The unguarded rollbackIfNotCommitted() in finally used to replace the
    // primary batch failure with the rollback failure; the primary failure must propagate with the
    // rollback failure attached via addSuppressed.
    @Test
    @Tag("2025")
    public void testBatchUpsert_FullSig_PreservesPrimaryFailureWhenRollbackFails() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
        toUpdate.setId(1L);
        toUpdate.setName("existing");
        IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
        toInsert.setId(2L);
        toInsert.setName("brandNew");
        List<IdAnnotatedEntity> entities = List.of(toUpdate, toInsert);

        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("existing");

        // The classification query finds only the "existing" row -> one update + one insert -> transactional path.
        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
        Mockito.doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));

        DataSource ds = Mockito.mock(DataSource.class);
        Connection conn = Mockito.mock(Connection.class);
        DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        Mockito.doThrow(new SQLException("rollback failed")).when(conn).rollback();
        Mockito.doReturn(ds).when(dao).dataSource();

        final SQLException primary = new SQLException("primary batch-insert failure");
        Mockito.doThrow(primary).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        final SQLException thrown = assertThrows(SQLException.class, () -> dao.batchUpsert(entities, List.of("name"), 10));

        assertSame(primary, thrown, "the primary batch failure must propagate, not the rollback failure");
        assertEquals(1, thrown.getSuppressed().length, "the rollback failure should be attached as suppressed");
    }

    @Test
    public void testBatchUpsert_FullSig_IgnoresSelfSuppressionFromRollback() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    // is one): a failure is thrown as is after the scope is completed. The IDs batchInsert wrote are put back by batchInsert itself
    // (registered with the transaction it runs in), not by batchUpsert.
    @Test
    public void testBatchUpsert_FullSig_FailureCompletesItsScopeAndLeavesIdRestoreToBatchInsert() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
        Mockito.doThrow(primary).when(dao).batchUpdate(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        final var columns = JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class);
        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class)).thenReturn(columns);
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);

            assertSame(primary, assertThrows(SQLException.class, () -> dao.batchUpsert(List.of(toUpdate, toInsert), List.of("name"), 10)));
            assertEquals(99L, toInsert.getId(), "the mocked batchInsert registered no restore");
            Mockito.verify(tran, Mockito.never()).commit();
            Mockito.verify(tran).rollbackIfNotCommitted();
        }
    }

    // refresh variants validate input and short-circuit empty collections.
    @Test
    public void testRefresh_NullEntity() {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.refresh(null));
    }

    @Test
    public void testRefresh_NotFound() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(null);

        assertFalse(dao.refresh(entity, List.of("name")));
    }

    @Test
    public void testBatchRefresh_EmptyEntities() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), 5));
    }

    @Test
    public void testBatchRefresh_WithPropNames_EmptyEntities() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 5));
    }

    // refresh(entity, propNames) — dbEntity found, copies into entity and returns true (lines 1448-1453).
    @Test
    public void testRefresh_WithProps_EntityFound() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(5L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(5L);
        dbEntity.setName("fresh");

        when(dao.getOrNull(ArgumentMatchers.anyLong(), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertEquals("fresh", entity.getName());
    }

    // A column that is now SQL NULL must overwrite the stale in-memory value (the default Beans.mergeInto keeps it).
    @Test
    public void testRefresh_WithProps_CopiesNullDatabaseValue() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(5L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(5L);

        when(dao.getOrNull(ArgumentMatchers.anyLong(), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertNull(entity.getName());
    }

    // refresh(entity) single-arg — delegates to refresh(entity, propNames) (lines 1406-1411).
    @Test
    public void testRefresh_SingleArg() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("test");

        Mockito.doReturn(true).when(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.any(Collection.class));

        assertTrue(dao.refresh(entity));
        Mockito.verify(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.any(Collection.class));
    }

    // batchRefresh(entities, batchSize) — non-empty path delegates to full signature (lines 1498-1506).
    @Test
    public void testBatchRefresh_WithBatchSize_NonEmpty() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(2L);
        entity.setName("X");
        List<IdAnnotatedEntity> entities = List.of(entity);

        Mockito.doReturn(2).when(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.any(Collection.class), ArgumentMatchers.eq(3));

        assertEquals(2, dao.batchRefresh(entities, 3));
        Mockito.verify(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.any(Collection.class), ArgumentMatchers.eq(3));
    }

    // batchRefresh(entities, propNamesToRefresh, batchSize) — non-empty entities, DB returns entities, copies and returns refreshed count (lines 1563-1588).
    @Test
    public void testBatchRefresh_WithPropsAndBatchSize_EntityFound() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("stale");
        List<IdAnnotatedEntity> entities = List.of(entity);
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(7L);
        dbEntity.setName("fresh");

        // batchRefresh queries batches directly via list(selectPropNames, condition) rather than batchGet.
        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        int count = dao.batchRefresh(entities, List.of("name"), 2);

        assertEquals(1, count);
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testBatchRefresh_WithPropsAndBatchSize_CopiesNullDatabaseValue() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("stale");
        IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(7L);

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 2));
        assertNull(entity.getName());
    }

    // batchUpsert with multiple unique props — checks second prop in the validation loop (lines 1305-1309).
    @Test
    public void testBatchUpsert_FullSig_SecondPropUnknown_Throws() {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("id", "nonExistent"), 5));
    }

    // batchRefresh(entities, propNamesToRefresh, batchSize) — dbEntities empty (lines 1574-1575).
    @Test
    public void testBatchRefresh_DbEntitiesEmpty_ReturnsZero() throws SQLException {
        IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(0, dao.batchRefresh(List.of(entity), List.of("name"), 5));
    }

    // TODO: batchUpsert(entities, uniquePropNamesForQuery, batchSize) full signature (lines 1303-1380)
    // involves Seq.of, batchInsert, batchUpdate, SqlTransaction, and EntityId/Seid — requires DB integration.

    // batchUpsert/batchRefresh derive the entity class from the first element of the collection; a null first
    // element must be rejected with a meaningful IAE instead of a bare NPE out of first.getClass().
    @Test
    @Tag("2025")
    public void testBatchOverloads_NullFirstElement_ThrowIae() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> withNullFirst = Arrays.asList((IdAnnotatedEntity) null);
        final String expected = "The first element in the specified collection 'entities' cannot be null";

        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, 2)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, List.of("name"), 5)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, 0)).getMessage());
        // F027: BatchUpsert.execute validates matchPropNames and batchSize before copying/scanning entities.
        assertEquals("'matchPropNames' cannot be null or empty",
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, List.of(), 0)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullFirst, 5)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullFirst, List.of("name"), 5)).getMessage());

        final List<IdAnnotatedEntity> withNullLater = Arrays.asList(new IdAnnotatedEntity(), null);
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullLater, List.of("name"), 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullLater, 2));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNullLater, List.of("name"), 2));
    }

    static class BaseCrudEntity {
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

    // A subclass the DAO does not persist: its extra id property and column exist only here.
    static final class SubCrudEntity extends BaseCrudEntity {
        @Id
        private Long subKey;
        private String extra;

        public Long getSubKey() {
            return subKey;
        }

        public void setSubKey(final Long subKey) {
            this.subKey = subKey;
        }

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    interface BaseCrudEntityDao extends CrudDao<BaseCrudEntity, Long, BaseCrudEntityDao> {
    }

    private static BaseCrudEntityDao baseCrudEntityDao() {
        final BaseCrudEntityDao dao = Mockito.mock(BaseCrudEntityDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Mockito.doReturn(BaseCrudEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    // upsert/batchUpsert of an entity subclass resolve the match property names against the DAO's entity class: a property
    // only the subclass declares has no column, so it is rejected before any lookup (it used to be resolved on the entity's
    // runtime class and queried).
    @Test
    public void testUpsertAndBatchUpsert_EntitySubclass_RejectsSubclassOnlyMatchProperty() throws SQLException {
        final BaseCrudEntityDao dao = baseCrudEntityDao();
        final SubCrudEntity entity = new SubCrudEntity();
        entity.setId(1L);
        entity.setExtra("x");

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.upsert(entity, List.of("extra"))).getMessage().contains("extra"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(entity), List.of("extra"), 10)).getMessage().contains("extra"));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(entity), List.of("extra")));

        verify(dao, Mockito.never()).findOnlyOne(ArgumentMatchers.any(Condition.class));
        verify(dao, Mockito.never()).list(ArgumentMatchers.any(Condition.class));
    }

    // upsert(entity) and batchUpsert(entities[, batchSize]) of an entity subclass match by the id properties of the DAO's entity
    // class, not by those of the subclass (whose extra id property has no column).
    @Test
    public void testUpsertAndBatchUpsert_EntitySubclass_MatchByTheDaoEntityClassIds() throws SQLException {
        final BaseCrudEntityDao dao = baseCrudEntityDao();
        final SubCrudEntity entity = new SubCrudEntity();
        entity.setId(1L);
        entity.setSubKey(7L);
        final List<SubCrudEntity> entities = List.of(entity);

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.<Collection<String>> any());
        Mockito.doReturn(List.of(entity))
                .when(dao)
                .batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.anyInt());

        assertSame(entity, dao.upsert(entity));
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.eq(List.of("id")));

        assertEquals(List.of(entity), dao.batchUpsert(entities, 10));
        verify(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.eq(List.of("id")), ArgumentMatchers.eq(10));
    }

    // upsert(entity, cond) of an entity subclass updates the loaded row with the id and update properties of the DAO's entity
    // class: by its id when complete, else by cond with the DAO entity's updatable properties only (the subclass's id and
    // columns used to decide both).
    @SuppressWarnings("unchecked")
    @Test
    public void testUpsertWithCondition_EntitySubclass_UpdatesByTheDaoEntityClass() throws SQLException {
        final BaseCrudEntityDao dao = baseCrudEntityDao();
        final Condition cond = Mockito.mock(Condition.class);
        final SubCrudEntity entity = new SubCrudEntity();
        entity.setId(1L);
        entity.setName("new");

        // The loaded row is a subclass instance too, so the merge accepts the subclass's properties; only the class that decides
        // the id and update properties differs (its subKey is null: as an id property it would select the by-cond path).
        final SubCrudEntity stored = new SubCrudEntity();
        stored.setId(1L);
        stored.setName("old");
        Mockito.doReturn(Optional.of(stored)).when(dao).findOnlyOne(cond);
        Mockito.doReturn(1).when(dao).update(stored);

        assertSame(stored, dao.upsert(entity, cond));
        assertEquals("new", stored.getName());
        verify(dao).update(stored);

        // A null id component: the row is addressed by cond, and only the DAO entity's updatable properties are assigned (not extra).
        final SubCrudEntity storedWithNullId = new SubCrudEntity();
        storedWithNullId.setName("old");
        final SubCrudEntity entity2 = new SubCrudEntity();
        entity2.setName("newer");
        Mockito.doReturn(Optional.of(storedWithNullId)).when(dao).findOnlyOne(cond);
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(storedWithNullId), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.same(cond));

        assertSame(storedWithNullId, dao.upsert(entity2, cond));
        assertEquals("newer", storedWithNullId.getName());
        final org.mockito.ArgumentCaptor<Collection<String>> propNames = org.mockito.ArgumentCaptor.forClass(Collection.class);
        verify(dao).update(ArgumentMatchers.same(storedWithNullId), propNames.capture(), ArgumentMatchers.same(cond));
        assertEquals(List.of("name"), List.copyOf(propNames.getValue()));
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
}
