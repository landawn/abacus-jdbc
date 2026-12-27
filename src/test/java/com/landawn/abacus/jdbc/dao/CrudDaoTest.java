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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Entity;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Optional;

public class CrudDaoTest extends TestBase {

    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Runnable> ON_TARGET_LOOKUP = new ThreadLocal<>();

    // ==================== ID Helpers ====================

    @Test
    public void testIdExtractor() {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertNull(dao.idExtractor());
    }

    @Test
    public void testGenerateId_UnsupportedOperation() {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, dao::generateId);
        assertEquals("ID generation is not supported by default", e.getMessage());
    }

    // ==================== Insert ====================

    @Test
    public void testBatchInsert_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(1L);

        when(dao.batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities));
        verify(dao).batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchInsert_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(1L);
        final List<String> props = List.of("name");

        when(dao.batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert(entities, props));
        verify(dao).batchInsert(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchInsert_NamedInsertUsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<Long> ids = List.of(3L);

        when(dao.batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(ids);

        assertEquals(ids, dao.batchInsert("insertUser", entities));
        verify(dao).batchInsert("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Read (get / batchGet / count / notExists) ====================

    @Test
    public void testGet_WrapsEntityInOptional() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();

        when(dao.getOrNull(9L)).thenReturn(entity);

        final Optional<TestEntity> result = dao.get(9L);

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
        verify(dao).getOrNull(9L);
    }

    @Test
    public void testGet_WithSelectPropNamesWrapsEntityInOptional() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();

        when(dao.getOrNull(10L, List.of("name"))).thenReturn(entity);

        final Optional<TestEntity> result = dao.get(10L, List.of("name"));

        assertTrue(result.isPresent());
        assertSame(entity, result.orElseNull());
    }

    @Test
    public void testBatchGet_UsesDefaultSelectionAndBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L, 2L);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null);
        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids));
        assertEquals(entities, dao.batchGet(ids, (Collection<String>) null));
    }

    @Test
    public void testBatchGet_WithBatchSize_UsesNullSelectProps() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L, 2L);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(entities).when(dao).batchGet(ids, (Collection<String>) null, 500);

        assertEquals(entities, dao.batchGet(ids, 500));
        verify(dao).batchGet(ids, (Collection<String>) null, 500);
    }

    @Test
    public void testBatchGet_WithSelectPropsOnly_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("id", "name");

        Mockito.doReturn(entities).when(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(entities, dao.batchGet(ids, props));
        verify(dao).batchGet(ids, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testCountByIds_RejectsOverflowAcrossBatches() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = LongStream.rangeClosed(0, JdbcUtil.DEFAULT_BATCH_SIZE).boxed().toList();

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

    // A null composite (Map) id among non-null ids is ignored by the id condition; it must not be rejected as
    // "all null" just because de-duplication/chunking leaves it alone in the last chunk.
    @Test
    public void testBatchGetAndCount_CompositeMapIdsWithTrailingNull_NotRejectedByChunking() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testNotExists_DelegatesToExists() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.exists(5L)).thenReturn(false);
        assertTrue(dao.notExists(5L));

        when(dao.exists(5L)).thenReturn(true);
        assertFalse(dao.notExists(5L));
    }

    // ==================== Update ====================

    @Test
    public void testUpdateById_SinglePropRejectsInvalidArguments() {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "Alice", 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "Alice", (Long) null));
    }

    // The single-property update defaults pass a mutable map to update(Map, ...): a Jdbc.Handler or an override of update(Map, ...)
    // may add a column (e.g. an audit timestamp), so the map must stay mutable.
    @Test
    public void testSinglePropUpdate_PassesMutableMap_Checked() throws SQLException {
        final CheckedUpsertDao dao = checkedUpsertDao(UpsertEntity.class);
        final Map<String, Object> byCond = new HashMap<>();
        final Map<String, Object> byId = new HashMap<>();

        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byCond))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byId))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Long.class));

        assertEquals(1, dao.update("name", "x", Filters.eq("id", 1L)));
        assertEquals(Map.of("name", "x", "updatedAt", 123L), byCond);

        assertEquals(1, dao.update("name", "y", 7L));
        assertEquals(Map.of("name", "y", "updatedAt", 123L), byId);

        // A null value is kept as an entry (SET name = NULL).
        byId.clear();
        assertEquals(1, dao.update("name", null, 7L));
        assertTrue(byId.containsKey("name"));
        assertNull(byId.get("name"));
    }

    @Test
    public void testSinglePropUpdate_PassesMutableMap_Unchecked() {
        final UncheckedUpsertDao dao = uncheckedUpsertDao(UpsertEntity.class);
        final Map<String, Object> byCond = new HashMap<>();
        final Map<String, Object> byId = new HashMap<>();

        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byCond))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byId))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Long.class));

        assertEquals(1, dao.update("name", "x", Filters.eq("id", 1L)));
        assertEquals(Map.of("name", "x", "updatedAt", 123L), byCond);

        assertEquals(1, dao.update("name", "y", 7L));
        assertEquals(Map.of("name", "y", "updatedAt", 123L), byId);
    }

    @Test
    public void testBatchUpdate_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities));
        verify(dao).batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpdate_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("name");

        when(dao.batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchUpdate(entities, props));
        verify(dao).batchUpdate(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Upsert & BatchUpsert ====================

    @Test
    public void testUpsert_SingleArg_DelegatesToUpsertWithIdPropNames() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("X");

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());

        assertSame(entity, dao.upsert(entity));
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.anyList());
    }

    @Test
    public void testUpsert_InsertPath_WhenEntityNotFound() throws SQLException {
        final IdentifiedCrudDao dao = Mockito.mock(IdentifiedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testUpsert_UpdatePath_IgnoresId() throws SQLException {
        final IdentifiedCrudDao dao = Mockito.mock(IdentifiedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testUpsert_UpdatePath_NoIdField_CopiesAllFields() throws SQLException {
        final NoIdCrudDao dao = Mockito.mock(NoIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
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
    public void testBatchUpsert_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<TestEntity> result = List.of(new TestEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities));
        verify(dao).batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_EmptyEntities() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), 2).size());
    }

    @Test
    public void testBatchUpsert_ConcurrentlyEmptiedNonListCollectionReturnsEmpty() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final Collection<IdAnnotatedEntity> concurrentlyEmptied = new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<IdAnnotatedEntity> iterator() {
                return java.util.Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };

        assertTrue(dao.batchUpsert(concurrentlyEmptied, 2).isEmpty());
        verify(dao, Mockito.never()).batchUpsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());
    }

    @Test
    public void testBatchUpsert_NonEmptyEntities_DelegatesToFullSignature() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        final List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));

        assertEquals(result, dao.batchUpsert(entities, 2));
        verify(dao).batchUpsert(ArgumentMatchers.same(entities), ArgumentMatchers.anyList(), ArgumentMatchers.eq(2));
    }

    @Test
    public void testBatchUpsert_WithUniquePropNames_UsesDefaultBatchSize() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());
        final List<String> uniqueProps = List.of("name");
        final List<IdAnnotatedEntity> result = List.of(new IdAnnotatedEntity());

        Mockito.doReturn(result).when(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(result, dao.batchUpsert(entities, uniqueProps));
        verify(dao).batchUpsert(entities, uniqueProps, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchUpsert_FullSig_EmptyEntities_ReturnsEmpty() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchUpsert(List.of(), List.of("name"), 5).size());
    }

    @Test
    public void testBatchUpsert_FullSig_UnknownUniqueProp_Throws() {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> entities = List.of(new IdAnnotatedEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("nonExistent"), 5));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(entities, List.of("id", "nonExistent"), 5));
    }

    @Test
    public void testBatchUpsert_FullSig_NonPositiveBatchSizeOrEmptyUniqueProps_Throws() {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of("name"), 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(new IdAnnotatedEntity()), List.of(), 5));
    }

    @Test
    public void testBatchUpsert_InvalidMatchPropNames_RejectedAlsoForEmptyEntities_Checked() {
        final CheckedUpsertDao dao = checkedUpsertDao(UpsertEntity.class);

        assertNamesValidated((entities, names) -> dao.batchUpsert(entities, names, 10));
        assertNamesValidated(dao::batchUpsert);
    }

    @Test
    public void testBatchUpsert_InvalidMatchPropNames_RejectedAlsoForEmptyEntities_Unchecked() {
        final UncheckedUpsertDao dao = uncheckedUpsertDao(UpsertEntity.class);

        assertNamesValidated((entities, names) -> dao.batchUpsert(entities, names, 10));
        assertNamesValidated(dao::batchUpsert);
    }

    @Test
    public void testBatchUpsert_ValidMatchPropNames_EmptyEntitiesReturnsEmptyList() throws SQLException {
        final CheckedUpsertDao checked = checkedUpsertDao(UpsertEntity.class);
        final UncheckedUpsertDao unchecked = uncheckedUpsertDao(UpsertEntity.class);

        assertTrue(checked.batchUpsert(null, List.of("name"), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), List.of("id", "name"), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), List.of("name")).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of()).isEmpty());

        assertTrue(unchecked.batchUpsert(null, List.of("name"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("id", "name"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("name")).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of()).isEmpty());
    }

    @Test
    public void testBatchUpsert_NoTargetEntityClass_EmptyEntities_OnlyBlankNamesRejected() throws SQLException {
        final CheckedUpsertDao checked = checkedUpsertDao(null);
        final UncheckedUpsertDao unchecked = uncheckedUpsertDao(null);

        assertTrue(checked.batchUpsert(List.of(), List.of("anything"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("anything"), 10).isEmpty());

        final String nullNameMessage = "'matchPropNames' cannot contain a null, empty or blank property name: [name, null]";
        final String blankNameMessage = "'matchPropNames' cannot contain a null, empty or blank property name: [ ]";

        assertEquals(nullNameMessage,
                assertThrows(IllegalArgumentException.class, () -> checked.batchUpsert(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertEquals(blankNameMessage, assertThrows(IllegalArgumentException.class, () -> checked.batchUpsert(null, List.of(" "), 10)).getMessage());
        assertEquals(nullNameMessage,
                assertThrows(IllegalArgumentException.class, () -> unchecked.batchUpsert(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertEquals(blankNameMessage, assertThrows(IllegalArgumentException.class, () -> unchecked.batchUpsert(null, List.of(" "), 10)).getMessage());

        // With an entity, its class resolves the names.
        assertNoSuchProperty("noSuchProp", () -> checked.batchUpsert(List.of(new UpsertEntity()), List.of("noSuchProp"), 10));
        assertNoSuchProperty("noSuchProp", () -> unchecked.batchUpsert(List.of(new UpsertEntity()), List.of("noSuchProp"), 10));
    }

    @Test
    public void testBatchUpsert_EmptyMatchPropNamesOrBadBatchSize_StillRejectedForEmptyEntities() {
        final CheckedUpsertDao dao = checkedUpsertDao(UpsertEntity.class);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), List.of(), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), null, 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), List.of("name"), 0));
    }

    @Test
    @Tag("2025")
    public void testBatchUpsert_FullSig_PreservesPrimaryFailureWhenRollbackFails() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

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
            verify(tran, Mockito.never()).commit();
            verify(tran).rollbackIfNotCommitted();
        }
    }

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

    @SuppressWarnings("unchecked")
    @Test
    public void testUpsertWithCondition_EntitySubclass_UpdatesByTheDaoEntityClass() throws SQLException {
        final BaseCrudEntityDao dao = baseCrudEntityDao();
        final Condition cond = Mockito.mock(Condition.class);
        final SubCrudEntity entity = new SubCrudEntity();
        entity.setId(1L);
        entity.setName("new");

        final SubCrudEntity stored = new SubCrudEntity();
        stored.setId(1L);
        stored.setName("old");
        Mockito.doReturn(Optional.of(stored)).when(dao).findOnlyOne(cond);
        Mockito.doReturn(1).when(dao).update(stored);

        assertSame(stored, dao.upsert(entity, cond));
        assertEquals("new", stored.getName());
        verify(dao).update(stored);

        final SubCrudEntity storedWithNullId = new SubCrudEntity();
        storedWithNullId.setName("old");
        final SubCrudEntity entity2 = new SubCrudEntity();
        entity2.setName("newer");
        Mockito.doReturn(Optional.of(storedWithNullId)).when(dao).findOnlyOne(cond);
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(storedWithNullId), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.same(cond));

        assertSame(storedWithNullId, dao.upsert(entity2, cond));
        assertEquals("newer", storedWithNullId.getName());
        final ArgumentCaptor<Collection<String>> propNames = ArgumentCaptor.forClass(Collection.class);
        verify(dao).update(ArgumentMatchers.same(storedWithNullId), propNames.capture(), ArgumentMatchers.same(cond));
        assertEquals(List.of("name"), List.copyOf(propNames.getValue()));
    }

    @Test
    public void testUpsert_MultiRowUpdateThrowsDuplicateResultException() throws SQLException {
        final Condition idCond = Filters.eq("id", 1L);
        final Condition codeCond = Filters.eq("code", "A");

        // Checked CrudDao with non-null ID: crud.update(row) > 1 -> DuplicateResultException.
        final IdAnnotatedCrudDao checkedCrud = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(Mockito.mock(DataSource.class)).when(checkedCrud).dataSource();
        Mockito.doReturn(IdAnnotatedEntity.class).when(checkedCrud).targetEntityClass();
        final IdAnnotatedEntity existingId = new IdAnnotatedEntity();
        existingId.setId(1L);
        existingId.setName("old");
        Mockito.doReturn(Optional.of(existingId)).when(checkedCrud).findOnlyOne(ArgumentMatchers.any(Condition.class));
        Mockito.doReturn(2).when(checkedCrud).update(ArgumentMatchers.any(IdAnnotatedEntity.class));

        final IdAnnotatedEntity inputId = new IdAnnotatedEntity();
        inputId.setId(1L);
        inputId.setName("new");
        assertThrows(DuplicateResultException.class, () -> checkedCrud.upsert(inputId, idCond));
        assertThrows(DuplicateResultException.class, () -> checkedCrud.upsert(inputId));

        // Checked CrudDao on ids.isEmpty() branch: crud.update(row) > 1 -> DuplicateResultException.
        final NoIdCrudItemDao noIdCheckedCrud = Mockito.mock(NoIdCrudItemDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(Mockito.mock(DataSource.class)).when(noIdCheckedCrud).dataSource();
        Mockito.doReturn(NoIdCrudItem.class).when(noIdCheckedCrud).targetEntityClass();
        Mockito.doReturn(Optional.of(new NoIdCrudItem("A", "old"))).when(noIdCheckedCrud).findOnlyOne(codeCond);
        Mockito.doReturn(2).when(noIdCheckedCrud).update(ArgumentMatchers.any(NoIdCrudItem.class));
        assertThrows(DuplicateResultException.class, () -> noIdCheckedCrud.upsert(new NoIdCrudItem("A", "new"), codeCond));
    }

    // ==================== Refresh & BatchRefresh ====================

    @Test
    public void testRefresh_NullEntity() {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertThrows(IllegalArgumentException.class, () -> dao.refresh(null));
    }

    @Test
    public void testRefresh_SingleArg() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);
        entity.setName("test");

        Mockito.doReturn(true).when(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.any(Collection.class));

        assertTrue(dao.refresh(entity));
        verify(dao).refresh(ArgumentMatchers.same(entity), ArgumentMatchers.any(Collection.class));
    }

    @Test
    public void testRefresh_NotFound() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(3L);

        when(dao.getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.anyCollection())).thenReturn(null);

        assertFalse(dao.refresh(entity, List.of("name")));
    }

    @Test
    public void testRefresh_WithProps_EntityFound() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(5L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(5L);
        dbEntity.setName("fresh");

        when(dao.getOrNull(ArgumentMatchers.anyLong(), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testRefresh_WithProps_CopiesNullDatabaseValue() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(5L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(5L);

        when(dao.getOrNull(ArgumentMatchers.anyLong(), ArgumentMatchers.anyCollection())).thenReturn(dbEntity);

        assertTrue(dao.refresh(entity, List.of("name")));
        assertNull(entity.getName());
    }

    @Test
    public void testBatchRefresh_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doReturn(1).when(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities));
        verify(dao).batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_WithPropNames_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());
        final List<String> props = List.of("name");

        Mockito.doReturn(1).when(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertEquals(1, dao.batchRefresh(entities, props));
        verify(dao).batchRefresh(entities, props, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchRefresh_EmptyEntities() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);

        assertEquals(0, dao.batchRefresh(List.of(), 5));
        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 5));
    }

    @Test
    public void testBatchRefresh_WithBatchSize_NonEmpty() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(2L);
        entity.setName("X");
        final List<IdAnnotatedEntity> entities = List.of(entity);

        Mockito.doReturn(2).when(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.any(Collection.class), ArgumentMatchers.eq(3));

        assertEquals(2, dao.batchRefresh(entities, 3));
        verify(dao).batchRefresh(ArgumentMatchers.eq(entities), ArgumentMatchers.any(Collection.class), ArgumentMatchers.eq(3));
    }

    @Test
    public void testBatchRefresh_WithPropsAndBatchSize_EntityFound() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("stale");
        final List<IdAnnotatedEntity> entities = List.of(entity);
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(7L);
        dbEntity.setName("fresh");

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        final int count = dao.batchRefresh(entities, List.of("name"), 2);

        assertEquals(1, count);
        assertEquals("fresh", entity.getName());
    }

    @Test
    public void testBatchRefresh_WithPropsAndBatchSize_CopiesNullDatabaseValue() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(7L);
        entity.setName("stale");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(7L);

        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("name"), 2));
        assertNull(entity.getName());
    }

    @Test
    public void testBatchRefresh_DbEntitiesEmpty_ReturnsZero() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        entity.setId(1L);

        Mockito.doReturn(List.of()).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

        assertEquals(0, dao.batchRefresh(List.of(entity), List.of("name"), 5));
    }

    @Test
    @Tag("2025")
    public void testBatchOverloads_NullFirstElement_ThrowIae() throws SQLException {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<IdAnnotatedEntity> withNullFirst = Arrays.asList((IdAnnotatedEntity) null);
        final String expected = "The first element in the specified collection 'entities' cannot be null";

        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, 2)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, List.of("name"), 5)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(withNullFirst, 0)).getMessage());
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

    // ==================== Delete ====================

    @Test
    public void testBatchDelete_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        when(dao.batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(1);

        assertEquals(1, dao.batchDelete(entities));
        verify(dao).batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testBatchDeleteByIds_UsesDefaultBatchSize() throws SQLException {
        final TestCrudDao dao = Mockito.mock(TestCrudDao.class, Mockito.CALLS_REAL_METHODS);
        final List<Long> ids = List.of(1L, 2L);

        when(dao.batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE)).thenReturn(2);

        assertEquals(2, dao.batchDeleteByIds(ids));
        verify(dao).batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Async ====================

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

    // ==================== Null-ID Writes Integration (H2) ====================

    @Nested
    @Tag("integration")
    class NullIdWriteIntegrationTests {
        private JdbcDataSource ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:crud_null_id_writes_" + UUID.randomUUID());
            keeper = ds.getConnection();
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void writesOfAnEntityWithANullIdChangeNoRow(final boolean unchecked) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE null_id_item(id BIGINT, name VARCHAR(10))");
                stmt.execute("INSERT INTO null_id_item VALUES(NULL,'a'),(1,'b')");
            }
            final CrudDao<NullIdItem, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedNullIdItemCrudDao.class, ds)
                    : JdbcUtil.createDao(NullIdItemCrudDao.class, ds);
            final NullIdItem input = new NullIdItem(null, "new");

            assertEquals(0, dao.update(input));
            assertEquals(0, dao.update(input, List.of("name")));
            assertEquals(0, dao.batchUpdate(List.of(input, input)));
            assertEquals(0, dao.delete(input));
            assertEquals(0, dao.batchDelete(List.of(input, input)));
            assertEquals(List.of("a", "b"), dao.list(Filters.expr("1 = 1 ORDER BY name")).stream().map(NullIdItem::getName).toList());
        }
    }

    // ==================== DataSource Routing Integration (H2) ====================

    @Nested
    @Tag("2025")
    @Tag("integration")
    class DataSourceRoutingIntegrationTests {

        @Test
        void batchGetReadsEveryChunkFromOneDatabase() throws SQLException {
            checkRoute(false,
                    (dao, source) -> assertEquals(List.of("first", "second"), dao.batchGet(List.of(1L, 2L), 1).stream().map(RouteItem::getLabel).toList()),
                    "first");
        }

        @Test
        void countReadsEveryChunkFromOneDatabase() throws SQLException {
            checkRoute(true, (dao, source) -> assertEquals(2, dao.count(List.of(1L, 2L), 1)), "first");
        }

        @Test
        void batchRefreshReadsEveryChunkFromOneDatabase() throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<RouteItem> items = List.of(new RouteItem(1L, "old"), new RouteItem(2L, "old"));
                assertEquals(2, dao.batchRefresh(items, 1));
                assertEquals("second", items.getLast().getLabel());
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchRefreshConfirmsTextAliasesInOneBatchOnTheSameDatabase(final boolean unchecked) throws SQLException {
            final JdbcDataSource first = new JdbcDataSource();
            final JdbcDataSource other = new JdbcDataSource();
            first.setURL("jdbc:h2:mem:route_text_first_" + System.nanoTime());
            other.setURL("jdbc:h2:mem:route_text_other_" + System.nanoTime());

            try (Connection a = first.getConnection();
                 Connection b = other.getConnection()) {
                for (final Connection conn : List.of(a, b)) {
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE route_text_item (id VARCHAR_IGNORECASE(10) PRIMARY KEY, label VARCHAR(32))");
                }
                JdbcUtil.executeUpdate(a, "INSERT INTO route_text_item VALUES ('abc', 'first')");
                JdbcUtil.executeUpdate(b, "INSERT INTO route_text_item VALUES ('abc', 'other')");

                ROUTE.set(() -> first);
                final CrudDao<RouteTextItem, String, ?> dao = unchecked ? JdbcUtil.createDao(RoutedUncheckedTextDao.class, first)
                        : JdbcUtil.createDao(RoutedTextDao.class, first);

                ROUTE.set(() -> {
                    ROUTE.set(() -> other);
                    return first;
                });
                final List<RouteTextItem> items = List.of(new RouteTextItem("abc", "old"), new RouteTextItem("ABC", "old"));
                assertEquals(2, dao.batchRefresh(items));
                assertEquals(List.of("first", "first"), items.stream().map(item -> item.label).toList());

                assertNull(DaoUtil.pinnedDataSource(dao));
                assertSame(other, dao.dataSource());
            } finally {
                ROUTE.remove();
            }
        }

        @Test
        void upsertWritesToTheDatabaseSelectedForTheTransactionCheck() throws SQLException {
            checkRoute(false, (dao, source) -> dao.upsert(new RouteItem(1L, "changed")), "changed");
        }

        @Test
        void batchUpsertUsesTheSameDatabaseForTheTransactionLookupsAndWrites() throws SQLException {
            checkRoute(true, (dao, source) -> dao.batchUpsert(List.of(new RouteItem(1L, "changed"), new RouteItem(2L, "changed")), 1), "changed");
        }

        @ParameterizedTest
        @ValueSource(strings = { "single", "batch", "batchSized", "uncheckedSingle", "uncheckedBatch" })
        void cacheScopeRoutingCannotChangeTheUpsertMatchColumn(final String mode) throws SQLException {
            checkRoute(mode.startsWith("unchecked"), (dao, source) -> {
                final List<String> names = new ArrayList<>(List.of("id"));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    names.set(0, "label");
                    return route.get();
                });

                final RouteItem input = new RouteItem(1L, "second");
                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                    final RouteItem result = switch (mode) {
                        case "single", "uncheckedSingle" -> dao.upsert(input, names);
                        case "batch" -> dao.batchUpsert(List.of(input), names).getFirst();
                        default -> dao.batchUpsert(List.of(input), names, 1).getFirst();
                    };
                    assertEquals(List.of("label"), names);
                    assertEquals(1L, result.getId());
                }
            }, "second");
        }

        @Test
        void uncheckedUpsertParticipatesInTheExistingTransactionAndRollsBackWithIt() throws SQLException {
            checkRoute(true, (dao, source) -> {
                try (var transaction = JdbcUtil.beginTransaction(source)) {
                    dao.upsert(new RouteItem(1L, "pending"));
                    try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 1")) {
                        assertEquals("pending", query.queryForString().get());
                    }
                    transaction.rollbackIfNotCommitted();
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(strings = { "default", "columns", "sql" })
        void emptyBatchInsertSnapshotsDoNotResolveADataSource(final String mode) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<RouteItem> rows = new ArrayList<>(List.of(new RouteItem(3L, "filtered"))) {
                    @Override
                    public Object[] toArray() {
                        clear();
                        return super.toArray();
                    }
                };
                final List<Long> keys = switch (mode) {
                    case "default" -> dao.batchInsert(rows, 1);
                    case "columns" -> dao.batchInsert(rows, List.of("id", "label"), 1);
                    case "sql" -> dao.batchInsert("INSERT INTO route_item (id, label) VALUES (:id, :label)", rows, 1);
                    default -> throw new AssertionError(mode);
                };
                assertEquals(List.of(), keys);
                assertSame(source, dao.dataSource(), "The first route should still be available");
            }, "first");
        }

        @Test
        void renderingASingleParameterDoesNotReplaceTheBatchRows() throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<String> names = new ArrayList<>(List.of("requested"));
                final Object parameter = new Object() {
                    @Override
                    public String toString() {
                        names.set(0, "replacement");
                        return ":name";
                    }
                };

                ((RoutedDao) dao).writeName(parameter, names);
                assertEquals(List.of("replacement"), names);
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 3")) {
                    assertEquals(List.of("requested"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
        void routingCannotChangeBatchRowsOrSqlFragmentLists(final boolean cached, final boolean update) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<Long> ids = new ArrayList<>(List.of(update ? 2L : 3L));
                final List<String> label = new ArrayList<>(List.of("'requested'"));
                final String[] assignments = { "label = 'requested'" };
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    ids.set(0, update ? 1L : 4L);
                    label.set(0, "'replacement'");
                    assignments[0] = "label = 'replacement'";
                    return route.get();
                });
                try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                    if (update) {
                        assertEquals(1, ((RoutedDao) dao).writeLabel(assignments, ids));
                    } else {
                        ((RoutedDao) dao).writeWithLabel(label, ids);
                    }
                }

                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                    assertEquals(update ? List.of("first", "requested") : List.of("first", "second", "requested"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
        void routedInsertKeepsRequestedPropertiesInACacheScope(final boolean unchecked, final boolean save) throws SQLException {
            checkRoute(unchecked, (dao, source) -> {
                final List<String> names = new ArrayList<>(List.of("id", "label"));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    names.remove("label");
                    return route.get();
                });

                final RouteItem item = new RouteItem(3L, "requested");
                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                    if (save) {
                        dao.save(item, names);
                    } else {
                        assertEquals(3L, dao.insert(item, names));
                    }
                }

                assertEquals(List.of("id"), names);
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 3")) {
                    assertEquals(List.of("requested"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @CsvSource({ "list,false", "list,true", "update,false", "update,true", "map,false", "map,true", "mapById,true" })
        void dialectDetectionAndCacheRoutingKeepTheRequestedColumns(final String operation, final boolean cached) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final Supplier<DataSource> route = ROUTE.get();
                final List<String> selection = new ArrayList<>(List.of("label"));
                final Map<String, Object> updates = new LinkedHashMap<>(Map.of("label", "requested"));
                ROUTE.set(() -> {
                    selection.set(0, "list".equals(operation) ? "id" : "label = 'replacement'");
                    updates.put("label", "replacement");
                    return route.get();
                });

                final var condition = Filters.expr("id = 2 // note");
                try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                    switch (operation) {
                        case "list" -> {
                            final RouteItem row = dao.list(selection, condition).getFirst();
                            assertEquals("second", row.getLabel());
                            assertNull(row.getId());
                        }
                        case "update" -> assertEquals(1, dao.update(new RouteItem(2L, "requested"), selection, condition));
                        case "map" -> assertEquals(1, dao.update(updates, condition));
                        case "mapById" -> assertEquals(1, dao.update(updates, 2L));
                        default -> throw new AssertionError(operation);
                    }
                }
                assertEquals("replacement", updates.get("label"));
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 2")) {
                    assertEquals(List.of("list".equals(operation) ? "second" : "requested"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(strings = { "prepareQuery", "prepareNamedQuery", "forEach", "paginate" })
        void dialectDetectionKeepsTheProjectionOutsideTheCacheWrapper(final String operation) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final Supplier<DataSource> route = ROUTE.get();
                final List<String> selection = new ArrayList<>(List.of("label"));
                ROUTE.set(() -> {
                    selection.set(0, "id");
                    return route.get();
                });

                final var condition = Filters.expr("id = 2 // note\n ORDER BY id");
                final List<String> values = new ArrayList<>();
                switch (operation) {
                    case "prepareQuery", "prepareNamedQuery" -> {
                        try (var query = operation.equals("prepareQuery") ? dao.prepareQuery(selection, condition)
                                : dao.prepareNamedQuery(selection, condition)) {
                            values.addAll(query.list(String.class));
                        }
                    }
                    case "forEach" -> dao.forEach(selection, condition, row -> values.add(row.getString(1)));
                    case "paginate" -> {
                        final Jdbc.ResultExtractor<String> text = row -> row.next() ? row.getString(1) : null;
                        try (var pages = dao.paginate(selection, condition, 2, (q, previous) -> {
                        }, text)) {
                            values.add(pages.first().get());
                        }
                    }
                    default -> throw new AssertionError(operation);
                }
                assertEquals(List.of("id"), selection);
                assertEquals(List.of("second"), values);
            }, "first");
        }

        @Test
        void routingAnUpdateMapDoesNotCollapseEqualKeysOrDropNullValues() throws SQLException {
            checkRoute(false, (dao, source) -> {
                final Map<String, Object> duplicate = new IdentityHashMap<>();
                duplicate.put(new String("label"), "one");
                duplicate.put(new String("label"), "two");
                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                    assertThrows(IllegalArgumentException.class, () -> dao.update(duplicate, 2L));

                    final Map<String, Object> updates = new LinkedHashMap<>();
                    updates.put("label", null);
                    assertEquals(1, dao.update(updates, 2L));
                }
                try (var query = JdbcUtil.prepareQuery(source, "SELECT id FROM route_item WHERE label IS NULL")) {
                    assertEquals(List.of(2L), query.list(Long.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void invalidatingAnEmptyInputViewDuringRoutingCannotEvictRowsOrFailTheWrite(final boolean inTransaction) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<Long> backing = new ArrayList<>();
                final List<Long> ids = backing.subList(0, 0);
                final Supplier<DataSource> route = ROUTE.get();
                final Map<String, Object> entries = new LinkedHashMap<>();
                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries))) {
                    ROUTE.set(() -> source);
                    assertEquals("second", dao.getOrNull(2L).getLabel());
                    assertEquals(1, entries.size());
                    final Object cached = entries.values().iterator().next();
                    ROUTE.set(() -> {
                        backing.add(2L);
                        return route.get();
                    });
                    try (var transaction = inTransaction ? JdbcUtil.beginTransaction(source) : null) {
                        assertEquals(0, dao.batchDeleteByIds(ids, 1));
                        if (transaction != null) {
                            transaction.commit();
                        }
                    }

                    assertEquals(1, entries.size(), "An empty batch must not evict the cached row");
                    assertSame(cached, entries.values().iterator().next());
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void clearingTheCallersBatchCannotSkipCacheInvalidation(final boolean unchecked) throws SQLException {
            checkRoute(unchecked, (dao, source) -> {
                final Supplier<DataSource> route = ROUTE.get();
                final List<Long> ids = new ArrayList<>(List.of(2L));
                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                    ROUTE.set(() -> source);
                    assertEquals("second", dao.getOrNull(2L).getLabel());
                    ROUTE.set(() -> {
                        ids.clear();
                        return route.get();
                    });
                    assertEquals(1, dao.batchDeleteByIds(ids, 1));
                    assertEquals(List.of(), ids);

                    final Supplier<DataSource> next = ROUTE.get();
                    ROUTE.set(() -> source);
                    assertNull(dao.getOrNull(2L), "The cached row must be evicted when the captured batch executed");
                    ROUTE.set(next);
                }
            }, "first");
        }

        @ParameterizedTest
        @CsvSource({ "save,false", "save,true", "update,false", "update,true", "delete,false", "delete,true", "deleteIds,false", "deleteIds,true" })
        void routingCannotChangeTheValidatedBatchWrite(final String mode, final boolean cached) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<RouteItem> rows = new ArrayList<>(List.of(new RouteItem(mode.equals("save") ? 3L : 2L, "requested")));
                final List<Long> ids = new ArrayList<>(List.of(2L));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    rows.set(0, new RouteItem(mode.equals("save") ? 4L : 1L, "replacement"));
                    ids.set(0, 1L);
                    return route.get();
                });

                try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                    switch (mode) {
                        case "save" -> dao.batchSave(rows, 1);
                        case "update" -> dao.batchUpdate(rows, 1);
                        case "delete" -> dao.batchDelete(rows, 1);
                        case "deleteIds" -> dao.batchDeleteByIds(ids, 1);
                        default -> throw new AssertionError(mode);
                    }
                }

                assertEquals("replacement", rows.getFirst().getLabel());
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                    final List<String> expected = switch (mode) {
                        case "save" -> List.of("first", "second", "requested");
                        case "update" -> List.of("first", "requested");
                        default -> List.of("first");
                    };
                    assertEquals(expected, query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(strings = { "upsert", "upsertById", "uncheckedUpsert", "insert", "uncheckedInsert", "annotatedInsert" })
        void cacheScopeRoutingCannotSubstituteBatchRows(final String mode) throws SQLException {
            final boolean insert = mode.equals("insert") || mode.endsWith("Insert");
            checkRoute(mode.startsWith("unchecked"), (dao, source) -> {
                final List<RouteItem> rows = new ArrayList<>(List.of(new RouteItem(insert ? 3L : 1L, "requested")));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    rows.set(0, new RouteItem(insert ? 4L : 2L, "replacement"));
                    return route.get();
                });

                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                    switch (mode) {
                        case "upsertById" -> dao.batchUpsert(rows);
                        case "upsert", "uncheckedUpsert" -> dao.batchUpsert(rows, List.of("id"), 1);
                        case "annotatedInsert" -> ((RoutedDao) dao).writeItems(rows);
                        default -> dao.batchInsert(rows);
                    }
                }

                assertEquals("replacement", rows.getFirst().getLabel());
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                    assertEquals(insert ? List.of("first", "second", "requested") : List.of("requested", "second"), query.list(String.class));
                }
            }, insert ? "first" : "requested");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void customCacheReceivesTheDeclaredArgumentWhileTheInsertUsesTheCapturedRows(final boolean afterCommit) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final Set<RouteItem> rows = new LinkedHashSet<>(List.of(new RouteItem(3L, "requested")));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    rows.clear();
                    rows.add(new RouteItem(4L, "replacement"));
                    return route.get();
                });

                final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
                final List<Object> seen = new ArrayList<>();
                Mockito.doAnswer(invocation -> {
                    final Object[] arguments = invocation.getArgument(3);
                    seen.add(arguments[0]);
                    return null;
                })
                        .when(cache)
                        .update(ArgumentMatchers.anyString(), ArgumentMatchers.isNull(), ArgumentMatchers.same(dao), ArgumentMatchers.any(),
                                ArgumentMatchers.any());

                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache);
                     var transaction = afterCommit ? JdbcUtil.beginTransaction(source) : null) {
                    ((RoutedDao) dao).writeSet(rows);
                    if (afterCommit) {
                        assertEquals(0, seen.size());
                        transaction.commit();
                    }
                }

                assertEquals(1, seen.size());
                assertSame(rows, seen.getFirst(), "A cache callback may cast its argument to the DAO method's declared Set type");
                assertEquals("replacement", rows.iterator().next().getLabel());
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id > 2 ORDER BY id")) {
                    assertEquals(List.of("requested"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void routingCannotReplaceALaterChunkOfArrayRows(final boolean transactional) throws SQLException {
            checkRoute(false, (dao, source) -> {
                final List<Object[]> rows = new ArrayList<>(List.of(new Object[] { 3L, "third" }, new Object[] { 4L, "fourth" }));
                final Supplier<DataSource> route = ROUTE.get();
                ROUTE.set(() -> {
                    rows.set(1, new Object[] { 5L, "replacement" });
                    return route.get();
                });

                if (transactional) {
                    ((RoutedDao) dao).writeValuesInTransaction(rows);
                } else {
                    ((RoutedDao) dao).writeValues(rows);
                }

                assertEquals("replacement", rows.getLast()[1]);
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id > 2 ORDER BY id")) {
                    assertEquals(List.of("third", "fourth"), query.list(String.class));
                }
            }, "first");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void idBasedUpsertCapturesRowsBeforeAskingTheDaoForItsEntityType(final boolean explicitSize) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:target_lookup_" + System.nanoTime());
            try (Connection connection = source.getConnection()) {
                JdbcUtil.executeUpdate(connection, "CREATE TABLE route_item (id BIGINT PRIMARY KEY, label VARCHAR(32))");
                JdbcUtil.executeUpdate(connection, "INSERT INTO route_item VALUES (1, 'first'), (2, 'second')");
                final RetargetableDao dao = JdbcUtil.createDao(RetargetableDao.class, source);
                final List<RouteItem> rows = new ArrayList<>(List.of(new RouteItem(1L, "requested")));
                ON_TARGET_LOOKUP.set(() -> rows.set(0, new RouteItem(2L, "replacement")));
                try {
                    if (explicitSize) {
                        dao.batchUpsert(rows, 1);
                    } else {
                        dao.batchUpsert(rows);
                    }
                } finally {
                    ON_TARGET_LOOKUP.remove();
                }
                assertEquals("replacement", rows.getFirst().getLabel());
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                    assertEquals(List.of("requested", "second"), query.list(String.class));
                }
            }
        }

        @Test
        void failedRouteResolutionAllowsARetryOnTheSameThread() throws SQLException {
            checkRoute(false, (dao, source) -> {
                final Supplier<DataSource> retry = ROUTE.get();
                final IllegalStateException failure = new IllegalStateException("route unavailable");
                ROUTE.set(() -> {
                    ROUTE.set(retry);
                    throw failure;
                });

                assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.count(List.of(1L, 2L), 1)));
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(2, dao.count(List.of(1L, 2L), 1));
            }, "first");
        }

        @Test
        void failedLookupRestoresTheRoute() throws SQLException {
            checkRoute(false,
                    (dao, source) -> assertThrows(DuplicateResultException.class, () -> dao.upsert(new RouteItem(1L, "changed"), Filters.alwaysTrue())),
                    "first");
        }

        private void checkRoute(final boolean unchecked, final Throwables.BiConsumer<CrudDao<RouteItem, Long, ?>, DataSource, SQLException> operation,
                final String expectedFirstLabel) throws SQLException {
            final JdbcDataSource first = new JdbcDataSource();
            final JdbcDataSource other = new JdbcDataSource();
            first.setURL("jdbc:h2:mem:route_first_" + System.nanoTime());
            other.setURL("jdbc:h2:mem:route_other_" + System.nanoTime());

            try (Connection a = first.getConnection();
                 Connection b = other.getConnection()) {
                for (final Connection conn : List.of(a, b)) {
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE route_item (id BIGINT PRIMARY KEY, label VARCHAR(32))");
                }
                JdbcUtil.executeUpdate(a, "INSERT INTO route_item VALUES (1, 'first'), (2, 'second')");
                JdbcUtil.executeUpdate(b, "INSERT INTO route_item VALUES (1, 'other')");

                ROUTE.set(() -> first);
                final CrudDao<RouteItem, Long, ?> dao = unchecked ? JdbcUtil.createDao(RoutedUncheckedDao.class, first)
                        : JdbcUtil.createDao(RoutedDao.class, first);

                ROUTE.set(() -> {
                    ROUTE.set(() -> other);
                    return first;
                });
                operation.accept(dao, first);
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertSame(other, dao.dataSource());
                assertEquals("other", dao.getOrNull(1L).getLabel());
                ROUTE.set(() -> first);
                assertEquals(expectedFirstLabel, dao.getOrNull(1L).getLabel());
            } finally {
                ROUTE.remove();
            }
        }
    }

    // ==================== Shared Helpers & Fixtures ====================

    private static BaseCrudEntityDao baseCrudEntityDao() {
        final BaseCrudEntityDao dao = Mockito.mock(BaseCrudEntityDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Mockito.doReturn(BaseCrudEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    private static CheckedUpsertDao checkedUpsertDao(final Class<?> targetEntityClass) {
        final CheckedUpsertDao dao = Mockito.mock(CheckedUpsertDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(targetEntityClass).when(dao).targetEntityClass();
        return dao;
    }

    private static UncheckedUpsertDao uncheckedUpsertDao(final Class<?> targetEntityClass) {
        final UncheckedUpsertDao dao = Mockito.mock(UncheckedUpsertDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(targetEntityClass).when(dao).targetEntityClass();
        return dao;
    }

    private static void assertNoSuchProperty(final String propName, final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
        assertTrue(e.getMessage().contains("'" + propName + "'"), e.getMessage());
    }

    private static void assertNamesValidated(final UpsertCall dao) {
        for (final List<UpsertEntity> entities : Arrays.<List<UpsertEntity>> asList(null, List.of(), List.of(new UpsertEntity()))) {
            assertNoSuchProperty("noSuchProp", () -> dao.call(entities, List.of("noSuchProp")));
            assertNoSuchProperty("noSuchProp", () -> dao.call(entities, List.of("name", "noSuchProp")));
            assertNoSuchProperty("null", () -> dao.call(entities, Arrays.asList("name", null)));
            assertNoSuchProperty("", () -> dao.call(entities, List.of("")));
            assertNoSuchProperty("  ", () -> dao.call(entities, List.of("  ")));
        }
    }

    private static Object addAuditColumn(final Map<String, Object> props, final Map<String, Object> seen) {
        props.put("updatedAt", 123L);
        seen.putAll(props);
        return 1;
    }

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

    interface ReadOnlyPropCrudDao extends CrudDao<ReadOnlyPropCrudEntity, Long, ReadOnlyPropCrudDao> {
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

    interface NoIdCrudDao extends CrudDao<NoIdEntity, Long, NoIdCrudDao> {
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

    public static final class UpsertEntity {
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

    interface CheckedUpsertDao extends CrudDao<UpsertEntity, Long, CheckedUpsertDao> {
    }

    interface UncheckedUpsertDao extends UncheckedCrudDao<UpsertEntity, Long, UncheckedUpsertDao> {
    }

    private interface UpsertCall {
        List<UpsertEntity> call(Collection<UpsertEntity> entities, Collection<String> matchPropNames) throws SQLException;
    }

    @Table("null_id_item")
    public static class NullIdItem {
        @Id
        private Long id;
        private String name;

        public NullIdItem() {
        }

        NullIdItem(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    public interface NullIdItemCrudDao extends CrudDao<NullIdItem, Long, NullIdItemCrudDao> {
    }

    public interface UncheckedNullIdItemCrudDao extends UncheckedCrudDao<NullIdItem, Long, UncheckedNullIdItemCrudDao> {
    }

    public interface RetargetableDao extends CrudDao<RouteItem, Long, RetargetableDao> {
        @Override
        default Class<RouteItem> targetEntityClass() {
            final Runnable callback = ON_TARGET_LOOKUP.get();
            if (callback != null) {
                callback.run();
            }
            return RouteItem.class;
        }
    }

    public interface RoutedDao extends CrudDao<RouteItem, Long, RoutedDao> {
        @Query(value = "INSERT INTO route_item (id, label) VALUES (:id, :label)", batch = true)
        void writeItems(List<RouteItem> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (:id, :label)", batch = true)
        void writeSet(Set<RouteItem> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, ?)", batch = true, batchSize = 1)
        void writeValues(List<Object[]> rows) throws SQLException;

        @Transactional
        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, ?)", batch = true, batchSize = 1)
        void writeValuesInTransaction(List<Object[]> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (3, {p})", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        void writeName(@SqlFragment("p") Object parameter, List<String> names) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, {label})", batch = true)
        void writeWithLabel(@SqlFragmentList("label") List<String> label, List<Long> ids) throws SQLException;

        @Query(value = "UPDATE route_item SET {assignments} WHERE id = ?", batch = true)
        int writeLabel(@SqlFragmentList("assignments") String[] assignments, List<Long> ids) throws SQLException;

        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedUncheckedDao extends UncheckedCrudDao<RouteItem, Long, RoutedUncheckedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedTextDao extends CrudDao<RouteTextItem, String, RoutedTextDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedUncheckedTextDao extends UncheckedCrudDao<RouteTextItem, String, RoutedUncheckedTextDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    @Table(name = "route_text_item")
    public static class RouteTextItem {
        @Id
        public String id;
        public String label;

        public RouteTextItem() {
        }

        RouteTextItem(final String id, final String label) {
            this.id = id;
            this.label = label;
        }
    }

    @Table(name = "route_item")
    public static class RouteItem {
        @Id
        private Long id;
        private String label;

        public RouteItem() {
        }

        RouteItem(final long id, final String label) {
            this.id = id;
            this.label = label;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class NoIdCrudItem {
        private String code;
        private String val;

        public NoIdCrudItem() {
        }

        public NoIdCrudItem(final String code, final String val) {
            this.code = code;
            this.val = val;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    interface NoIdCrudItemDao extends CrudDao<NoIdCrudItem, String, NoIdCrudItemDao> {
    }
}
