package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Month;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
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
import org.mockito.Mockito;

import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.BatchProjection;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.QueryOperation;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.u.Optional;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Tests for {@link CrudReadOps}: {@code get}, {@code notExists}, {@code batchGet}, {@code count(ids)},
 * {@code refresh}, {@code batchRefresh}, selection snapshotting, database-equal IDs, and handle release errors.
 */
public class CrudReadOpsTest extends TestBase {

    private static final ThreadLocal<Blob> HANDLE_RELEASE_BLOB = new ThreadLocal<>();
    private static final SQLException HANDLE_RELEASE_READ_FAILURE = new SQLException("read");
    private static final List<String> ALL_SNAPSHOT_NAMES = List.of("row-1", "row-2", "row-3", "row-4", "row-5");

    @BeforeAll
    static void registerNonBeanRecordKey() {
        Beans.registerNonBeanClass(NonBeanRecordKey.class);
        TypeFactory.registerType(NonBeanRecordKey.class, NonBeanRecordKey::value, NonBeanRecordKey::new);
    }

    private static IdAnnotatedCrudDao newDao() {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    private static List<Object> idParams(final Condition cond) {
        final List<Object> result = new ArrayList<>();

        for (final Object param : cond.parameters()) {
            result.add(param instanceof final DaoUtil.TypedParameter typedParameter ? typedParameter.value() : param);
        }

        return result;
    }

    private static void stubListByChunkIds(final IdAnnotatedCrudDao dao) throws SQLException {
        Mockito.doAnswer(inv -> {
            final Condition cond = inv.getArgument(1);
            final List<IdAnnotatedEntity> result = new ArrayList<>();
            for (final Object id : idParams(cond)) {
                result.add(new IdAnnotatedEntity((Long) id));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    private static List<Long> idsOf(final List<IdAnnotatedEntity> entities) {
        final List<Long> ids = new ArrayList<>(entities.size());
        for (final IdAnnotatedEntity e : entities) {
            ids.add(e.getId());
        }
        return ids;
    }

    // ==================== get / notExists ====================

    @Test
    public void testGet_EmptyWhenGetOrNullReturnsNull() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        when(dao.getOrNull(1L)).thenReturn(null);

        final Optional<IdAnnotatedEntity> result = dao.get(1L);

        assertFalse(result.isPresent());
        verify(dao).getOrNull(1L);
    }

    @Test
    public void testGet_WithSelectPropNames_DelegatesToGetOrNullWithSameProps() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity(2L);
        final List<String> props = List.of("id", "name");
        when(dao.getOrNull(2L, props)).thenReturn(entity);

        assertSame(entity, dao.get(2L, props).orElseNull());
        assertFalse(dao.get(3L, props).isPresent());
        verify(dao).getOrNull(2L, props);
        verify(dao).getOrNull(3L, props);
    }

    @Test
    public void testNotExists_NegatesExistsById() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        when(dao.exists(7L)).thenReturn(true, false);

        assertFalse(dao.notExists(7L));
        assertTrue(dao.notExists(7L));
    }

    // ==================== batchGet & count(ids) ====================

    @Test
    public void testLookupIdsCompareOnlyDeclaredIdProperties() {
        final List<String> names = List.of("tenantId", "rowId");
        final EntityId key = EntityId.of("tenantId", 1L, "rowId", 2L);
        final EntityId extra = EntityId.of("rowId", 2L, "tenantId", 1L, "name", "ignored");
        final EntityId other = EntityId.of("tenantId", 1L, "rowId", 3L);

        assertEquals(1, DaoUtil.distinctIds(List.of(key, extra), names, null).size());
        assertEquals(2, DaoUtil.distinctIds(List.of(key, other), names, null).size());

        final List<Map<String, Object>> maps = List.of(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 1L, "rowId", 2L, "name", "ignored"));
        final List<RowKey> beans = Arrays.asList(new RowKey(1L, 2L, "a"), new RowKey(1L, 2L, "b"), null, new RowKey(1L, null, "c"));
        final List<RowKeyRecord> records = List.of(new RowKeyRecord(1L, new byte[] { 7 }, "a"), new RowKeyRecord(1L, new byte[] { 7 }, "b"));
        assertEquals(1, DaoUtil.distinctIds(records, names, null).size(), "array components compare by content");

        for (final List<?> ids : List.of(maps, beans)) {
            final DaoUtil.LookupIds lookup = DaoUtil.distinctIds(ids, names, null);
            assertEquals(1, lookup.size());
            assertEquals(List.of(1L, 2L), lookup.condition(0, 1).parameters());
        }
    }

    @Test
    public void testBatchGet_EmptyIds_ReturnsEmptyWithoutQuerying() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertEquals(List.of(), dao.batchGet(List.of(), null, 10));
        assertEquals(List.of(), dao.batchGet((Collection<Long>) null, null, 10));
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchGet_NonPositiveBatchSize_RejectedEvenForEmptyIds() {
        final IdAnnotatedCrudDao dao = newDao();

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), null, 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), null, -1));
    }

    @Test
    public void testBatchGet_BlankSelectPropName_RejectedEvenForEmptyIds() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), Arrays.asList("name", " "), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), Arrays.asList("name", null), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of(""), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet((Collection<Long>) null, List.of(" ")));
        assertEquals(List.of(), dao.batchGet(List.of(), List.of(), 10));
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchGet_ChunksIdsByBatchSizeAndPreservesChunkOrder() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        stubListByChunkIds(dao);
        final List<Long> ids = List.of(1L, 2L, 3L, 4L, 5L);

        final List<IdAnnotatedEntity> result = dao.batchGet(ids, List.of("id"), 2);

        assertEquals(ids, idsOf(result));

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, times(3)).list(eq(List.of("id")), condCaptor.capture());
        final List<Condition> chunks = condCaptor.getAllValues();
        assertEquals(List.of(1L, 2L), idParams(chunks.get(0)));
        assertEquals(List.of(3L, 4L), idParams(chunks.get(1)));
        assertEquals(List.of(5L), idParams(chunks.get(2)));
    }

    @Test
    public void testBatchGet_BatchSizeEqualToIdCount_SingleChunk() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        stubListByChunkIds(dao);
        final List<Long> ids = List.of(1L, 2L, 3L);

        assertEquals(ids, idsOf(dao.batchGet(ids, null, 3)));
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchGet_DuplicateIdsAcrossChunks_QueriedOnceAndReturnedOnce() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        stubListByChunkIds(dao);

        final List<IdAnnotatedEntity> result = dao.batchGet(List.of(1L, 2L, 1L), null, 2);

        assertEquals(List.of(1L, 2L), idsOf(result));
        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), condCaptor.capture());
        assertEquals(List.of(1L, 2L), idParams(condCaptor.getValue()));
    }

    @Test
    public void testBatchGet_SetInput_IsQueriedInIterationOrder() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        stubListByChunkIds(dao);
        final Set<Long> ids = new LinkedHashSet<>(Arrays.asList(30L, 10L, 20L));

        assertEquals(List.of(30L, 10L, 20L), idsOf(dao.batchGet(ids, null, 10)));
    }

    @Test
    public void batchGetPreservesDistinctRowsInOneBatchAndSkipsTheirRepeatsInLaterBatches() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity first = new IdAnnotatedEntity(1L);
        final IdAnnotatedEntity second = new IdAnnotatedEntity(1L);
        final IdAnnotatedEntity last = new IdAnnotatedEntity(4L);
        Mockito.doReturn(List.of(first, second), List.of(new IdAnnotatedEntity(1L), last))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(List.of(first, second, last), dao.batchGet(List.of(1L, 2L, 3L, 4L), 2));
    }

    @Test
    public void testBatchGet_ChunkReturningMoreRowsThanItsIds_ThrowsDuplicateResult() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        Mockito.doReturn(List.of(new IdAnnotatedEntity(1L), new IdAnnotatedEntity(1L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final DuplicateResultException e = assertThrows(DuplicateResultException.class, () -> dao.batchGet(List.of(1L), null, 5));
        assertTrue(e.getMessage().contains("batchSize=5"));
    }

    @Test
    public void testBatchGet_RejectsMapIdsForSingleIdEntity() {
        final IdAnnotatedCrudDao dao = newDao();
        final List<Object> ids = List.of(Map.of("id", 1L));

        @SuppressWarnings({ "unchecked", "rawtypes" })
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> dao.batchGet((Collection) ids, null, 5));
        assertTrue(e.getMessage().contains("single id"));
    }

    @Test
    public void testBatchGetAndCount_CompositeBeanIdsWithoutEquals_DeduplicatedByIdValues() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<CompositeIdEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new CompositeIdEntity((Long) params.get(i), (Long) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        final List<CompositeId> ids = List.of(new CompositeId(1L, 2L), new CompositeId(3L, 4L), new CompositeId(1L, 2L));

        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(2, dao.batchGet(new LinkedHashSet<>(ids), null, 2).size());
        verify(dao, times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List<CompositeId> manyIds = new ArrayList<>();
        for (long i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new CompositeId(i, i));
        }
        manyIds.add(new CompositeId(0L, 0L));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCount_CompositeIdsOfAlternatingClasses_DeduplicatedAndFilteredPerClass() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        final List<List<Object>> queriedParams = new ArrayList<>();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            queriedParams.add(params);
            final List<CompositeIdEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new CompositeIdEntity((Long) params.get(i), (Long) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        final List ids = Arrays.asList(new CompositeId(1L, 2L), new CompositeIdRecord(1L, 2L), new CompositeId(3L, null), new CompositeIdRecord(5L, 6L),
                new CompositeIdRecord(7L, null), new CompositeId(5L, 6L), null, new CompositeId(8L, 9L));

        assertEquals(3, dao.batchGet(ids, null, 10).size());
        assertEquals(List.of(List.of(1L, 2L, 5L, 6L, 8L, 9L)), queriedParams);
        assertEquals(3, dao.count(ids));
    }

    @Test
    public void testBatchGetAndCount_CompositeBeanIdsWithArrayComponent_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<BinaryKeyEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new BinaryKeyEntity((Long) params.get(i), (byte[]) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        final List<BinaryKeyId> ids = List.of(new BinaryKeyId(1L, new byte[] { 1, 2 }), new BinaryKeyId(3L, new byte[] { 3 }),
                new BinaryKeyId(1L, new byte[] { 1, 2 }));

        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List<BinaryKeyId> manyIds = new ArrayList<>();
        for (long i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new BinaryKeyId(i, new byte[] { (byte) i }));
        }
        manyIds.add(new BinaryKeyId(0L, new byte[] { 0 }));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchGetAndCount_SetOfBinaryIds_DeduplicatedByContent() throws SQLException {
        final BinaryIdCrudDao dao = Mockito.mock(BinaryIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryIdEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<BinaryIdEntity> result = new ArrayList<>();
            for (final Object uid : idParams((Condition) inv.getArgument(1))) {
                result.add(new BinaryIdEntity((byte[]) uid));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size()).when(dao).count(ArgumentMatchers.any(Condition.class));

        final Set<byte[]> ids = new LinkedHashSet<>(List.of(new byte[] { 1, 2 }, new byte[] { 3 }, new byte[] { 1, 2 }));
        assertEquals(3, ids.size());

        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final Set<byte[]> manyIds = new LinkedHashSet<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new byte[] { (byte) i, (byte) (i >> 8) });
        }
        manyIds.add(new byte[] { 0, 0 });

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGet_CompositeMapIdsWithArrayValue_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<BinaryKeyEntity> result = new ArrayList<>();
            for (int i = 0, size = idParams((Condition) inv.getArgument(1)).size(); i < size; i += 2) {
                result.add(new BinaryKeyEntity());
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List mapIds = List.of(Map.of("tenantId", 1L, "uid", new byte[] { 1, 2 }), Map.of("tenantId", 3L, "uid", new byte[] { 3 }),
                Map.of("tenantId", 1L, "uid", new byte[] { 1, 2 }));

        assertEquals(2, dao.batchGet(mapIds, null, 2).size());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testCount_CompositeMapIdsWithArrayValue_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        final List mapIds = new ArrayList<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            mapIds.add(Map.of("tenantId", (long) i, "uid", new byte[] { (byte) i, (byte) (i >> 8) }));
        }
        mapIds.add(Map.of("tenantId", 0L, "uid", new byte[] { 0, 0 }));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(mapIds));
        verify(dao, times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGet_CompositeEntityIdAndMapIds_DeduplicatedByEquals() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<CompositeIdEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new CompositeIdEntity((Long) params.get(i), (Long) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List entityIds = List.of(EntityId.of("tenantId", 1L, "rowId", 2L), EntityId.of("tenantId", 3L, "rowId", 4L),
                EntityId.of("tenantId", 1L, "rowId", 2L));
        assertEquals(2, dao.batchGet(entityIds, null, 2).size());

        final List mapIds = List.of(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 3L, "rowId", 4L), Map.of("tenantId", 1L, "rowId", 2L));
        assertEquals(2, dao.batchGet(mapIds, null, 2).size());

        verify(dao, times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCount_EntityIdMixedWithMapOrBeanIds_IllegalArgumentInEitherOrder() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();

        final EntityId entityId = EntityId.of("tenantId", 1L, "rowId", 2L);
        final Map<String, Object> map = Map.of("tenantId", 3L, "rowId", 4L);
        final CompositeId bean = new CompositeId(5L, 6L);

        for (final List ids : List.of(List.of(entityId, map), List.of(map, entityId), List.of(entityId, bean), List.of(bean, entityId))) {
            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, 5), String.valueOf(ids));
            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids), String.valueOf(ids));
            assertThrows(IllegalArgumentException.class, () -> dao.count(ids), String.valueOf(ids));
        }

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testCount_SumsAcrossChunksAndDeduplicates() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final List<Long> ids = new ArrayList<>();
        for (long i = 0; i <= JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            ids.add(i);
        }
        ids.add(0L);

        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size()).when(dao).count(ArgumentMatchers.any(Condition.class));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE + 1, dao.count(ids));

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, times(2)).count(condCaptor.capture());
        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, idParams(condCaptor.getAllValues().get(0)).size());
        assertEquals(1, idParams(condCaptor.getAllValues().get(1)).size());
    }

    @Test
    public void testCount_EmptyIds_ReturnsZeroWithoutQuerying() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertEquals(0, dao.count(List.of()));
        assertEquals(0, dao.count((Collection<Long>) null));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCount_SingleId_RejectsNonScalarEvenAfterNullOrValidScalar() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        for (final Object badId : List.of(Map.of("id", 1L), EntityId.of("id", 1L), new IdAnnotatedEntity(1L), new RowKeyRecord(1L, new byte[] { 1 }, "x"))) {
            final List afterNull = Arrays.asList(null, badId);
            final List afterScalar = Arrays.asList(1L, badId);

            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(afterNull, null, 5));
            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(afterScalar, null, 5));
            assertThrows(IllegalArgumentException.class, () -> dao.count(afterNull));
            assertThrows(IllegalArgumentException.class, () -> dao.count(afterScalar));
        }

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCountBindTheValuesUsedForDeduplication() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        final Map<String, Object> changingId = Mockito.mock(Map.class);
        when(changingId.get("tenantId")).thenReturn(1L, 3L, 5L);
        when(changingId.get("rowId")).thenReturn(2L, 4L, 6L);
        final List ids = List.of(changingId);

        dao.batchGet(ids, null, 1);
        dao.count(ids);

        final ArgumentCaptor<Condition> conditions = ArgumentCaptor.forClass(Condition.class);
        verify(dao).list(ArgumentMatchers.<Collection<String>> isNull(), conditions.capture());
        assertEquals(List.of(1L, 2L), idParams(conditions.getValue()));
        verify(dao).count(conditions.capture());
        assertEquals(List.of(3L, 4L), idParams(conditions.getValue()));
        verify(changingId, times(2)).get("tenantId");
        verify(changingId, times(2)).get("rowId");
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCount_ReadIncompleteCompositeIdOncePerCall() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        final Map<String, Object> incomplete = Mockito.mock(Map.class);
        when(incomplete.get("tenantId")).thenReturn(1L);
        final List ids = List.of(incomplete, Map.of("tenantId", 2L));

        assertTrue(dao.batchGet(ids, null, 1).isEmpty());
        verify(incomplete).get("tenantId");
        verify(incomplete).get("rowId");
        assertEquals(0, dao.count(ids));
        verify(incomplete, times(2)).get("tenantId");
        verify(incomplete, times(2)).get("rowId");
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGet_CompositeIds_DropsIncompleteIdsBeforeChunkingAndDuplicateCheck() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<CompositeIdEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new CompositeIdEntity((Long) params.get(i), (Long) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List ids = Arrays.asList(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 9L), null, Map.of("tenantId", 3L, "rowId", 4L));
        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        Mockito.doReturn(List.of(new CompositeIdEntity(1L, 2L), new CompositeIdEntity(1L, 2L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        final List oneMatchableOneIncomplete = Arrays.asList(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 9L));
        assertThrows(DuplicateResultException.class, () -> dao.batchGet(oneMatchableOneIncomplete, null, 2));
    }

    @Test
    public void testBatchGetAndCount_AcceptRegisteredNonBeanRecordAsSingleId() throws SQLException {
        assertTrue(Beans.isRecordClass(NonBeanRecordKey.class));
        assertFalse(Beans.isBeanClass(NonBeanRecordKey.class));
        assertTrue(Beans.isBeanClass(BeanRecordKey.class));

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:non_bean_record_id_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcUtil.executeUpdate(ds, "CREATE TABLE non_bean_record_id_row (id VARCHAR(32) PRIMARY KEY, name VARCHAR(32))");
        JdbcUtil.executeUpdate(ds, "INSERT INTO non_bean_record_id_row (id, name) VALUES ('a', 'one'), ('b', 'two'), ('c', 'three')");

        final NonBeanRecordIdRowDao dao = JdbcUtil.createDao(NonBeanRecordIdRowDao.class, ds);
        final UncheckedNonBeanRecordIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedNonBeanRecordIdRowDao.class, ds);
        final List<NonBeanRecordKey> ids = List.of(new NonBeanRecordKey("a"), new NonBeanRecordKey("c"), new NonBeanRecordKey("x"));

        assertEquals("one", dao.getOrNull(new NonBeanRecordKey("a")).getName());
        assertTrue(dao.exists(new NonBeanRecordKey("b")));

        assertEquals(List.of("one", "three"), dao.batchGet(ids).stream().map(NonBeanRecordIdRow::getName).sorted().toList());
        assertEquals(2, dao.count(ids));
        assertEquals(List.of("one", "three"), uncheckedDao.batchGet(ids).stream().map(NonBeanRecordIdRow::getName).sorted().toList());
        assertEquals(2, uncheckedDao.count(ids));

        final List<BeanRecordKey> beanIds = List.of(new BeanRecordKey("a"));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(beanIds));
        assertThrows(IllegalArgumentException.class, () -> dao.count(beanIds));
        assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchGet(beanIds));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(Map.of("id", "a"))));
    }

    @Test
    public void testBatchGetAndCount_NullElementsOfASingleId_MatchIsNullAndDoNotThrow() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:nullable_single_id_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcUtil.executeUpdate(ds, "CREATE TABLE nullable_id_row (id BIGINT, name VARCHAR(32))");
        JdbcUtil.executeUpdate(ds, "INSERT INTO nullable_id_row (id, name) VALUES (NULL, 'null id'), (1, 'one'), (2, 'two')");

        final NullableIdRowDao dao = JdbcUtil.createDao(NullableIdRowDao.class, ds);
        final UncheckedNullableIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedNullableIdRowDao.class, ds);

        final List<Long> nullAndOne = Arrays.asList(null, 1L);
        final List<Long> onlyNull = Arrays.asList((Long) null);
        final List<Long> allNull = Arrays.asList(null, null);

        assertEquals(List.of("null id", "one"), dao.batchGet(nullAndOne).stream().map(NullableIdRow::getName).sorted().toList());
        assertEquals(2, dao.count(nullAndOne));
        assertEquals(List.of("null id"), dao.batchGet(onlyNull).stream().map(NullableIdRow::getName).sorted().toList());
        assertEquals(1, dao.count(onlyNull));
        assertEquals(List.of("null id"), dao.batchGet(allNull).stream().map(NullableIdRow::getName).sorted().toList());
        assertEquals(1, dao.count(allNull));
        assertEquals(List.of("null id", "one"), dao.batchGet(nullAndOne, null, 1).stream().map(NullableIdRow::getName).sorted().toList());

        assertEquals(List.of("null id", "one"), uncheckedDao.batchGet(nullAndOne).stream().map(NullableIdRow::getName).sorted().toList());
        assertEquals(2, uncheckedDao.count(nullAndOne));
        assertEquals(List.of("null id"), uncheckedDao.batchGet(allNull).stream().map(NullableIdRow::getName).sorted().toList());
        assertEquals(1, uncheckedDao.count(allNull));
    }

    @Test
    public void testBatchGet_CrossBatchDedupWhenHandlerTogglesBlobColumn() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:comp_blob_toggle_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE comp_blob_row (code VARCHAR_IGNORECASE(32), line INT, name VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO comp_blob_row VALUES ('abc', 0, 'row1', X'010203')");
        }
        TogglePayloadHandler.CALL.set(0);
        final CompBlobDao dao = JdbcUtil.createDao(CompBlobDao.class, ds);
        final EntityId k1 = EntityId.of("code", "abc", "line", 0);
        final EntityId k2 = EntityId.of("code", "ABC", "line", 0);

        final List<CompBlobRow> rows = dao.batchGet(List.of(k1, k2), List.of("code", "line", "name"), 1);
        assertEquals(1, rows.size());
        assertEquals("abc", rows.getFirst().code);
    }

    @Test
    public void testBatchGet_InitialSelectionWithoutIdsStillDeduplicates() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:comp_blob_no_ids_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE comp_blob_row (code VARCHAR_IGNORECASE(32), line INT, name VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO comp_blob_row VALUES ('abc', 0, 'row1', NULL)");
        }
        final EntityId k1 = EntityId.of("code", "abc", "line", 0);
        final EntityId k2 = EntityId.of("code", "ABC", "line", 0);

        final AddIdsDao addIdsDao = JdbcUtil.createDao(AddIdsDao.class, ds);
        assertEquals(1, addIdsDao.batchGet(List.of(k1, k2), List.of("name"), 1).size());

        final DelegatingCompDao delegatingDao = JdbcUtil.createDao(DelegatingCompDao.class, ds);
        assertEquals(1, delegatingDao.batchGet(List.of(k1, k2), List.of("name"), 1).size());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchGetAndCount_SnapshotIdsBeforeEntityClassCallback() throws SQLException {
        final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        final List<Long> liveIds = new ArrayList<>(List.of(1L, 2L));
        doAnswer(inv -> {
            liveIds.clear();
            return IdAnnotatedEntity.class;
        }).when(dao).targetEntityClass();
        doReturn(List.of(new IdAnnotatedEntity(1L), new IdAnnotatedEntity(2L))).when(dao).list(anyCollection(), any(Condition.class));
        doReturn(2).when(dao).count(any(Condition.class));

        assertEquals(2, dao.batchGet(liveIds, List.of("id"), 10).size());

        liveIds.add(1L);
        liveIds.add(2L);
        assertEquals(2, dao.count(liveIds, 10));
    }

    @Test
    public void testCount_WithBatchSize() throws SQLException {
        final IdAnnotatedCrudDao checked = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(IdAnnotatedEntity.class).when(checked).targetEntityClass();
        doAnswer(inv -> ((Condition) inv.getArgument(0)).parameters().size()).when(checked).count(any(Condition.class));

        // Non-positive batchSize rejected even when ids is null or empty
        assertThrows(IllegalArgumentException.class, () -> checked.count(List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> checked.count(null, -1));

        assertEquals(0, checked.count(List.of(), 2));
        verify(checked, never()).count(any(Condition.class));

        // Deduplicates and chunks by batchSize
        final List<Long> ids = List.of(1L, 2L, 3L, 2L, 4L, 5L);
        assertEquals(5, checked.count(ids, 2));
        verify(checked, times(3)).count(any(Condition.class));
    }

    // ==================== refresh & batchRefresh ====================

    @Test
    public void testBatchRefresh_NullSingleIdEntity_LeftUnrefreshedInsteadOfNpe() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity saved = new IdAnnotatedEntity(1L);
        saved.setName("stale");
        final IdAnnotatedEntity unsaved = new IdAnnotatedEntity(null);
        unsaved.setName("new");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity(1L);
        dbEntity.setName("fresh");
        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(saved, unsaved), List.of("name"), 10));
        assertEquals("fresh", saved.getName());
        assertEquals("new", unsaved.getName());

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao).list(ArgumentMatchers.<Collection<String>> any(), condCaptor.capture());
        assertEquals(List.of(1L), idParams(condCaptor.getValue()));

        assertEquals(0, dao.batchRefresh(List.of(unsaved)));
        assertEquals("new", unsaved.getName());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchRefresh_EmptyEntities_StillValidatesPropNames() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 10));
        assertEquals(0, dao.batchRefresh(List.of(), List.of("NAME"), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("noSuchProp"), 10));
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [ ]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of(" "), 10)).getMessage());
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [name, null]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(new IdAnnotatedEntity(1L)), List.of("noSuchProp"), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("name"), 0));

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        Mockito.doReturn(null).when(dao).targetEntityClass();
        assertEquals(0, dao.batchRefresh(List.of(), List.of("anything"), 10));
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [name, ]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("name", ""), 10)).getMessage());
    }

    @Test
    public void testBatchRefresh_DuplicateRows_ThrowsBeforeModifyingAnyEntity() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity e1 = new IdAnnotatedEntity(1L);
        e1.setName("stale1");
        final IdAnnotatedEntity e2 = new IdAnnotatedEntity(2L);
        e2.setName("stale2");
        final IdAnnotatedEntity e3 = new IdAnnotatedEntity(3L);
        e3.setName("stale3");

        final IdAnnotatedEntity row1 = new IdAnnotatedEntity(1L);
        row1.setName("fresh1");
        final IdAnnotatedEntity row2 = new IdAnnotatedEntity(2L);
        row2.setName("fresh2");
        final IdAnnotatedEntity row2Again = new IdAnnotatedEntity(2L);
        row2Again.setName("fresh2b");

        Mockito.doReturn(List.of(row1, row2, row2Again)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(e1, e2, e3), List.of("name"), 10));
        assertEquals("stale1", e1.getName());
        assertEquals("stale2", e2.getName());
        assertEquals("stale3", e3.getName());
    }

    @Test
    public void testBatchRefresh_SameRowReturnedByTwoBatches_IsNotADuplicate() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity e1 = new IdAnnotatedEntity(1L);
        e1.setName("stale1");
        final IdAnnotatedEntity e1Too = new IdAnnotatedEntity(1L);
        e1Too.setName("stale1b");
        final IdAnnotatedEntity e2 = new IdAnnotatedEntity(2L);
        e2.setName("stale2");

        final IdAnnotatedEntity row1 = new IdAnnotatedEntity(1L);
        row1.setName("fresh1");

        Mockito.doReturn(List.of(row1)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(2, dao.batchRefresh(List.of(e1, e1Too, e2), List.of("name"), 1));
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh1", e1Too.getName());
        assertEquals("stale2", e2.getName());
        verify(dao, times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchRefresh_DuplicateRowsInALaterBatch_ThrowsBeforeModifyingAnyEntity() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity e1 = new IdAnnotatedEntity(1L);
        e1.setName("stale1");
        final IdAnnotatedEntity e2 = new IdAnnotatedEntity(2L);
        e2.setName("stale2");
        final IdAnnotatedEntity e3 = new IdAnnotatedEntity(3L);
        e3.setName("stale3");
        final IdAnnotatedEntity e4 = new IdAnnotatedEntity(4L);
        e4.setName("stale4");

        final IdAnnotatedEntity row1 = new IdAnnotatedEntity(1L);
        row1.setName("fresh1");
        final IdAnnotatedEntity row3 = new IdAnnotatedEntity(3L);
        row3.setName("fresh3");
        final IdAnnotatedEntity row3Again = new IdAnnotatedEntity(3L);
        row3Again.setName("fresh3b");

        Mockito.doReturn(List.of(row1))
                .doReturn(List.of(row3, row3Again))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(e1, e2, e3, e4), List.of("name"), 2));
        assertEquals("stale1", e1.getName());
        assertEquals("stale2", e2.getName());
        assertEquals("stale3", e3.getName());
        assertEquals("stale4", e4.getName());
    }

    @Test
    @Tag("integration")
    void upsertsRejectMatchPropertiesExcludedFromTheLoadedRow() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:excluded_match_" + System.nanoTime());
        try (Connection connection = ds.getConnection()) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE refresh_row(id BIGINT PRIMARY KEY, label VARCHAR(64), note VARCHAR(64), display VARCHAR(64))");
            JdbcUtil.executeUpdate(connection, "INSERT INTO refresh_row VALUES (1, 'initial', 'local', 'unsaved')");
            final WritableRowDao dao = JdbcUtil.createDao(WritableRowDao.class, ds);
            final RefreshRow row = new RefreshRow();
            row.setLabel("replacement");
            row.setNote("local");
            row.setDisplay("unsaved");
            for (final String excluded : List.of("note", "DISPLAY")) {
                final List<String> match = List.of(excluded);
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), match));
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(row), match));
                assertThrows(IllegalArgumentException.class, () -> dao.upsert(row, match));
            }
            assertEquals("initial", dao.getOrNull(1L).getLabel());
        }
    }

    @Test
    @Tag("integration")
    public void refreshRejectsExplicitlyExcludedColumnsEvenWithoutRows() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:refresh_columns_" + System.nanoTime());
        try (Connection connection = ds.getConnection()) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE refresh_row (id BIGINT PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(connection, "INSERT INTO refresh_row VALUES (1, 'fresh')");

            final RefreshDao checked = JdbcUtil.createDao(RefreshDao.class, ds);
            final UncheckedRefreshDao unchecked = JdbcUtil.createDao(UncheckedRefreshDao.class, ds);
            for (final CrudReadOps<RefreshRow, Long, ?> dao : List.of(checked, unchecked)) {
                final RefreshRow target = new RefreshRow();
                target.setId(1L);
                target.setNote("local");
                target.setDisplay("unsaved");
                assertTrue(dao.refresh(target));
                assertEquals("fresh", target.getLabel());
                assertEquals("local", target.getNote());
                assertEquals("unsaved", target.getDisplay());

                for (final String excluded : List.of("note", "DISPLAY")) {
                    final List<String> names = List.of("label", excluded);
                    assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), names, 1));
                    assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(target), names, 1));
                    assertThrows(IllegalArgumentException.class, () -> dao.refresh(target, names));
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void refreshSelectsEachResolvedPropertyOnceWhenTheIdWasAlreadyRequested() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity target = new IdAnnotatedEntity(1L);
        final IdAnnotatedEntity row = new IdAnnotatedEntity(1L);
        row.setName("changed");
        final List<String> names = List.of("NAME", "id", "name", "ID");
        Mockito.doReturn(row).when(dao).getOrNull(eq(1L), ArgumentMatchers.<Collection<String>> any());
        Mockito.doReturn(List.of(row)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertTrue(dao.refresh(target, names));
        assertEquals(1, dao.batchRefresh(List.of(target), names, 10));

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(eq(1L), selected.capture());
        verify(dao).list(selected.capture(), ArgumentMatchers.any(Condition.class));
        for (final Collection<String> projection : selected.getAllValues()) {
            assertEquals(List.of("name", "id"), List.copyOf(projection));
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testRefreshAndBatchRefresh_ResolveNameSpellingAndRejectUnknownOrBlank() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity(1L);
        entity.setName("stale");
        final IdAnnotatedEntity row = new IdAnnotatedEntity(1L);
        row.setName("fresh");

        Mockito.doReturn(row).when(dao).getOrNull(eq(1L), ArgumentMatchers.<Collection<String>> any());
        assertTrue(dao.refresh(entity, List.of("NAME")));
        assertEquals("fresh", entity.getName());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(eq(1L), selected.capture());
        assertTrue(selected.getValue().contains("name"), String.valueOf(selected.getValue()));
        assertFalse(selected.getValue().contains("NAME"), String.valueOf(selected.getValue()));

        entity.setName("stale");
        Mockito.doReturn(List.of(row)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("NAME"), 10));
        assertEquals("fresh", entity.getName());

        for (final List<String> bad : List.of(List.of("noSuchProp"), List.of(" "))) {
            final IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class, () -> dao.refresh(entity, bad));
            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(entity), bad, 10));
            if (bad.get(0).isBlank()) {
                assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: " + bad, e1.getMessage());
            } else {
                assertTrue(e1.getMessage().startsWith("Property 'noSuchProp' is not a valid property of "), e1.getMessage());
            }
            assertEquals(e1.getMessage(), e2.getMessage());
        }

        verify(dao, times(1)).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchRefresh_CompositeIdHoldingNull_IsNotQueriedOrCounted() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doReturn(List.of(new CompositeIdEntity(1L, 2L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final CompositeIdEntity complete = new CompositeIdEntity(1L, 2L);
        final CompositeIdEntity incomplete = new CompositeIdEntity(1L, null);

        assertEquals(1, dao.batchRefresh(List.of(incomplete, complete), List.of("rowId"), 10));
        assertNull(incomplete.getRowId());

        final ArgumentCaptor<Condition> cond = ArgumentCaptor.forClass(Condition.class);
        verify(dao).list(ArgumentMatchers.<Collection<String>> any(), cond.capture());
        assertEquals(List.of(1L, 2L), idParams(cond.getValue()));

        assertEquals(0, dao.batchRefresh(List.of(incomplete), List.of("rowId"), 10));
        verify(dao, times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testRefresh_EntitySubclass_UsesTheDaoEntityClass() throws SQLException {
        final BaseEntityDao dao = Mockito.mock(BaseEntityDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BaseEntity.class).when(dao).targetEntityClass();
        final BaseEntity row = new BaseEntity();
        row.setId(3L);
        row.setName("fresh");
        Mockito.doReturn(row).when(dao).getOrNull(eq(3L), ArgumentMatchers.<Collection<String>> any());

        final SubEntity entity = new SubEntity();
        entity.setId(3L);
        entity.setName("stale");
        entity.setExtra("kept");

        assertTrue(dao.refresh(entity));
        assertEquals("fresh", entity.getName());
        assertEquals("kept", entity.getExtra());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(eq(3L), selected.capture());
        assertFalse(selected.getValue().contains("extra"), String.valueOf(selected.getValue()));

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> dao.refresh(entity, List.of("extra")));
        assertTrue(e.getMessage().contains("extra"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(entity), List.of("extra"), 10));
    }

    @Test
    void testBatchRefresh_DeliversTheSameLiveBlobToBothOwnersOfOneKey() throws SQLException {
        final CompBlobDao dao = mock(CompBlobDao.class, CALLS_REAL_METHODS);
        doReturn(CompBlobRow.class).when(dao).targetEntityClass();
        final CompBlobRow loaded = new CompBlobRow();
        loaded.code = "A";
        loaded.line = 7;
        loaded.payload = mock(Blob.class);
        doReturn(List.of(loaded)).when(dao).list(anyCollection(), any(Condition.class));

        final CompBlobRow first = new CompBlobRow();
        final CompBlobRow second = new CompBlobRow();
        for (final CompBlobRow target : List.of(first, second)) {
            target.code = loaded.code;
            target.line = loaded.line;
        }

        assertEquals(2, dao.batchRefresh(List.of(first, second), List.of("payload"), 10));
        verify(dao).list(anyCollection(), any(Condition.class));
        assertSame(loaded.payload, first.payload);
        assertSame(loaded.payload, second.payload);
        verify(loaded.payload, never()).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testRefreshAndBatchRefresh_DefensiveSelectionCopies() throws SQLException {
        final RefreshItemDao dao = mock(RefreshItemDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshItem.class).when(dao).targetEntityClass();

        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(1);
            sel.clear();
            return new RefreshItem(1L, "c1", "fresh");
        }).when(dao).getOrNull(any(Long.class), anyCollection());

        final RefreshItem target = new RefreshItem(1L, "oldCode", "oldName");
        assertTrue(dao.refresh(target, List.of("name")));
        assertEquals("fresh", target.name);
        assertEquals("oldCode", target.code);

        final List<List<String>> seen = new ArrayList<>();
        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(0);
            seen.add(new ArrayList<>(sel));
            sel.clear();
            return List.of(new RefreshItem(1L, "c1", "r1"));
        }).when(dao).list(anyCollection(), any(Condition.class));

        final RefreshItem b1 = new RefreshItem(1L, "keep1", "old1");
        final RefreshItem b2 = new RefreshItem(2L, "keep2", "old2");
        assertEquals(1, dao.batchRefresh(List.of(b1, b2), List.of("id", "name"), 1));
        assertEquals(List.of(List.of("id", "name"), List.of("id", "name")), seen);
        assertEquals("r1", b1.name);
        assertEquals("keep1", b1.code);
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchRefresh_OneAndTwoArgSnapshotBeforeEntityClassCallback() throws SQLException {
        final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        final IdAnnotatedEntity liveItem = new IdAnnotatedEntity(1L);
        liveItem.setName("old");
        final List<IdAnnotatedEntity> live = new ArrayList<>(List.of(liveItem));
        doAnswer(inv -> {
            live.clear();
            return IdAnnotatedEntity.class;
        }).when(dao).targetEntityClass();
        final IdAnnotatedEntity fresh = new IdAnnotatedEntity(1L);
        fresh.setName("fresh");
        doReturn(List.of(fresh)).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(1, dao.batchRefresh(live));
        final IdAnnotatedEntity liveItem2 = new IdAnnotatedEntity(1L);
        liveItem2.setName("old2");
        live.add(liveItem2);
        assertEquals(1, dao.batchRefresh(live, 5));

        final AtomicInteger iterCount = new AtomicInteger();
        final Collection<IdAnnotatedEntity> singleTraversal = new AbstractCollection<>() {
            @Override
            public Iterator<IdAnnotatedEntity> iterator() {
                if (iterCount.incrementAndGet() > 1) {
                    throw new AssertionError("Should traverse entities only once");
                }
                final IdAnnotatedEntity e = new IdAnnotatedEntity(1L);
                e.setName("old");
                return List.of(e).iterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };
        doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        assertEquals(1, dao.batchRefresh(singleTraversal, 5));
        assertEquals(1, iterCount.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchRefresh_VerifyMissingKeysProbesSelectOnlyIdColumns() throws SQLException {
        // Use String-keyed composite entity so checkAliases & checkMisses are both true.
        final CompBlobDao strDao = mock(CompBlobDao.class, CALLS_REAL_METHODS);
        doReturn(CompBlobRow.class).when(strDao).targetEntityClass();
        doReturn(null).when(strDao).dataSource();
        final List<List<String>> strSelections = new ArrayList<>();
        final AtomicInteger strCall = new AtomicInteger();
        doAnswer(inv -> {
            final List<String> sel = new ArrayList<>(inv.getArgument(0));
            strSelections.add(sel);
            if (strCall.getAndIncrement() == 0) {
                final CompBlobRow row = new CompBlobRow();
                row.code = "completely_different";
                row.line = 9;
                row.name = "x";
                return List.of(row);
            }
            return List.of();
        }).when(strDao).list(anyCollection(), any(Condition.class));

        final CompBlobRow a = new CompBlobRow();
        a.code = "a";
        a.line = 1;
        final CompBlobRow b = new CompBlobRow();
        b.code = "b";
        b.line = 2;
        final CompBlobRow c = new CompBlobRow();
        c.code = "c";
        c.line = 3;
        final CompBlobRow d = new CompBlobRow();
        d.code = "d";
        d.line = 4;
        // 4 IDs cause verifyMissingKeys to split and invoke the group probe (group.size() < ids.size()).
        strDao.batchRefresh(List.of(a, b, c, d), List.of("code", "line", "name"), 10);

        // At least one probe call should select only ID columns [code, line].
        assertTrue(strSelections.stream().anyMatch(sel -> sel.equals(List.of("code", "line"))), () -> "Expected ID-only probe in: " + strSelections);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testBatchRefresh_CompositeIdNoHeapPollutionAndSingleRefreshProjection() throws SQLException {
        final RecordCompositeCrudDao compDao = mock(RecordCompositeCrudDao.class, CALLS_REAL_METHODS);
        doReturn(RecordCompEntity.class).when(compDao).targetEntityClass();

        final RecordCompEntity db1 = new RecordCompEntity(1L, 10L, "fresh1");
        final RecordCompEntity db2 = new RecordCompEntity(1L, 20L, "fresh2");
        doReturn(List.of(db1, db2)).when(compDao).list(anyCollection(), any(Condition.class));

        final RecordCompEntity e1 = new RecordCompEntity(1L, 10L, "stale1");
        final RecordCompEntity e2 = new RecordCompEntity(1L, 20L, "stale2");

        // Must NOT invoke batchGet (which would fail with ClassCastException / AssertionError).
        assertEquals(2, compDao.batchRefresh(List.of(e1, e2), List.of("name"), 10));
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh2", e2.getName());
        verify(compDao, times(1)).list(anyCollection(), any(Condition.class));

        // Composite-ID single-entity refresh(entity, propNames) selects ONLY requested props.
        doReturn(Optional.of(new RecordCompEntity(null, null, "checked-new"))).when(compDao).findOnlyOne(anyCollection(), any(Condition.class));
        final RecordCompEntity compTarget = new RecordCompEntity(1L, 10L, "old");
        assertTrue(compDao.refresh(compTarget, List.of("NAME")));
        assertEquals("checked-new", compTarget.getName());
        assertEquals(1L, compTarget.getTenantId());
        assertEquals(10L, compTarget.getItemId());
        final ArgumentCaptor<Collection<String>> compSelected = ArgumentCaptor.forClass(Collection.class);
        verify(compDao).findOnlyOne(compSelected.capture(), any(Condition.class));
        assertEquals(List.of("name"), List.copyOf(compSelected.getValue()));

        // Single-entity refresh(entity, propNames) must select ONLY canonical requested props (not append id).
        final IdAnnotatedCrudDao singleDao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(IdAnnotatedEntity.class).when(singleDao).targetEntityClass();
        final IdAnnotatedEntity target = new IdAnnotatedEntity(5L);
        target.setName("old");
        final IdAnnotatedEntity row = new IdAnnotatedEntity(null);
        row.setName("new");
        doReturn(row).when(singleDao).getOrNull(eq(5L), anyCollection());

        assertTrue(singleDao.refresh(target, List.of("NAME")));
        assertEquals("new", target.getName());
        assertEquals(5L, target.getId());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(singleDao).getOrNull(eq(5L), selected.capture());
        assertEquals(List.of("name"), List.copyOf(selected.getValue()));
    }

    @Test
    public void testBatchRefresh_UriIdsConsistentAcrossBatchSizes() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:uri_refresh_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE uri_key_item (id VARCHAR_IGNORECASE(64) PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO uri_key_item (id, label) VALUES ('/Foo', 'fresh')");

            final UriKeyCrudDao dao = JdbcUtil.createDao(UriKeyCrudDao.class, ds);

            for (final int batchSize : new int[] { 1, 2 }) {
                final UriKeyEntity upper = new UriKeyEntity(URI.create("/Foo"), "stale-upper");
                final UriKeyEntity lower = new UriKeyEntity(URI.create("/foo"), "stale-lower");

                final int refreshed = dao.batchRefresh(List.of(upper, lower), List.of("label"), batchSize);
                assertEquals(2, refreshed, "batchSize=" + batchSize + " must refresh both /Foo and /foo");
                assertEquals("fresh", upper.getLabel());
                assertEquals("fresh", lower.getLabel());
            }
        }
    }

    // ==================== Refresh Matching (Mocked) ====================

    @Nested
    class RefreshMatchingTests {
        private final MatchRowDao dao = mock(MatchRowDao.class, CALLS_REAL_METHODS);
        private final List<String> selection = List.of("label");

        @Test
        void batchGetAndCount_rejectNonemptyLookupsWithoutEntityMetadata() throws SQLException {
            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of("a", "b"), selection, 1));
            assertThrows(IllegalArgumentException.class, () -> dao.count(List.of("a", "b"), 1));
            verify(dao, never()).list(anyCollection(), any(Condition.class));
            verify(dao, never()).count(any(Condition.class));
        }

        @Test
        void batchGet_emptyMiddleBatchDoesNotResetDuplicateTracking() throws SQLException {
            final MatchRow first = new MatchRow("alpha", "original");
            doReturn(MatchRow.class).when(dao).targetEntityClass();
            doReturn(List.of(first), List.of(), List.of(new MatchRow("alpha", "alias"))).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(List.of(first), dao.batchGet(List.of("alpha", "missing", "ALPHA"), List.of("id", "label"), 1));
            verify(dao, times(3)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_rejectsANullFirstRowBeforeConsultingTheDao() {
            assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(Collections.singletonList(null), 1));
            verify(dao, never()).targetEntityClass();
        }

        @Test
        void batchRefresh_groupsRepeatedTargetsInOneTraversal() throws SQLException {
            final MatchRow first = new MatchRow("a", "first");
            final MatchRow second = new MatchRow("b", "second");
            final MatchRow repeated = new MatchRow("a", "repeated");
            final List<MatchRow> rows = List.of(first, second, repeated, new MatchRow(null, "skip"));
            final var input = new AbstractCollection<MatchRow>() {
                int traversals;

                @Override
                public Iterator<MatchRow> iterator() {
                    traversals++;
                    return rows.iterator();
                }

                @Override
                public int size() {
                    return rows.size();
                }
            };
            doReturn(MatchRow.class).when(dao).targetEntityClass();
            doReturn(List.of(new MatchRow("A", "alpha")), List.of(new MatchRow("b", "beta"))).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(3, dao.batchRefresh(input, List.of("id", "label"), 1));
            assertEquals(1, input.traversals);
            assertEquals(List.of(new MatchRow("A", "alpha"), new MatchRow("b", "beta"), new MatchRow("A", "alpha"), new MatchRow(null, "skip")), rows);
            verify(dao, times(2)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_groupsMissesAcrossBatchesAndCopiesOnlyVerifiedAliases() throws SQLException {
            final MatchRow first = new MatchRow("one", "old");
            final MatchRow alias = new MatchRow("uno", "old");
            final MatchRow second = new MatchRow("two", "old");
            final MatchRow missing = new MatchRow("missing", "keep");
            final MatchRow stored = new MatchRow("one", "updated");
            doReturn(List.of(stored), List.of(new MatchRow("two", "changed")), List.of(stored), List.of(stored), List.of()).when(dao)
                    .list(anyCollection(), any(Condition.class));

            assertEquals(3, dao.batchRefresh(List.of(first, alias, second, missing), selection, 2));
            assertEquals(new MatchRow("one", "updated"), first);
            assertEquals(new MatchRow("uno", "updated"), alias);
            assertEquals(new MatchRow("two", "changed"), second);
            assertEquals(new MatchRow("missing", "keep"), missing);
            verify(dao, times(5)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_numericAliasesVerifyScaleWithoutRetryingUnrelatedMisses() throws SQLException {
            final DecimalDao decimals = mock(DecimalDao.class, CALLS_REAL_METHODS);
            final DecimalRow first = new DecimalRow(new BigDecimal("1.00"), "old");
            final DecimalRow missing = new DecimalRow(BigDecimal.TEN, "keep");
            final DecimalRow stored = new DecimalRow(BigDecimal.ONE, "new");
            doReturn(List.of(stored), List.of(stored)).when(decimals).list(anyCollection(), any(Condition.class));

            assertEquals(1, decimals.batchRefresh(List.of(first, missing), selection, 2));
            assertEquals(new DecimalRow(new BigDecimal("1.00"), "new"), first);
            assertEquals(new DecimalRow(BigDecimal.TEN, "keep"), missing);
            verify(decimals, times(2)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_unexpectedDatabaseSpelling_rechecksExactAndMissingIdsBeforeMerging() throws SQLException {
            final MatchRow exact = new MatchRow("x", "old");
            final MatchRow alias = new MatchRow("aa", "old");
            final MatchRow aliasCopy = new MatchRow("aa", "copy");
            final MatchRow anotherCopy = new MatchRow("aa", "another copy");
            final MatchRow missing = new MatchRow("missing", "keep");
            final MatchRow stored = new MatchRow("a.a", "matched");
            final MatchRow updated = new MatchRow("x", "verified");
            doReturn(List.of(stored, new MatchRow("x", "initial")), List.of(updated), List.of(stored), List.of(stored), List.of()).when(dao)
                    .list(anyCollection(), any(Condition.class));

            assertEquals(4, dao.batchRefresh(List.of(exact, alias, missing, aliasCopy, anotherCopy), selection, 3));
            assertEquals(new MatchRow("x", "verified"), exact);
            assertEquals(new MatchRow("aa", "matched"), alias);
            assertEquals(alias, aliasCopy);
            assertEquals(alias, anotherCopy);
            assertEquals(new MatchRow("missing", "keep"), missing);
            verify(dao, times(5)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_nordicSpelling_rechecksOnlyTheAliasAndTheUnmatchedId() throws SQLException {
            final MatchRow exact = new MatchRow("x", "old");
            final MatchRow alias = new MatchRow("aa", "old");
            final MatchRow copy = new MatchRow("aa", "copy");
            final MatchRow missing = new MatchRow("missing", "keep");
            final MatchRow stored = new MatchRow("Å", "matched");
            doReturn(List.of(stored, new MatchRow("x", "initial")), List.of(stored), List.of()).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(3, dao.batchRefresh(List.of(exact, alias, missing, copy), selection, 3));
            assertEquals(new MatchRow("x", "initial"), exact);
            assertEquals(new MatchRow("aa", "matched"), alias);
            assertEquals(alias, copy);
            assertEquals(new MatchRow("missing", "keep"), missing);
            verify(dao, times(3)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_allIdsNeedVerification_skipsRepeatingTheWholeBatch() throws SQLException {
            final MatchRow alias = new MatchRow("aa", "old");
            final MatchRow missing = new MatchRow("missing", "keep");
            final MatchRow stored = new MatchRow("a.a", "matched");
            doReturn(List.of(stored), List.of(stored), List.of()).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(1, dao.batchRefresh(List.of(alias, missing), selection, 2));
            assertEquals(new MatchRow("aa", "matched"), alias);
            assertEquals(new MatchRow("missing", "keep"), missing);
            verify(dao, times(3)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_similarTextOnCaseSensitiveColumn_doesNotUpdateTheWrongId() throws SQLException {
            final MatchRow lower = new MatchRow("abc", "keep");
            final MatchRow upper = new MatchRow("ABC", "old");
            doReturn(List.of(new MatchRow("ABC", "changed")), List.of()).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(1, dao.batchRefresh(List.of(lower, upper), selection, 2));
            assertEquals(new MatchRow("abc", "keep"), lower);
            assertEquals(new MatchRow("ABC", "changed"), upper);
        }

        @Test
        void batchRefresh_verificationFailureDoesNotPartiallyUpdateTheTargets() throws SQLException {
            final MatchRow first = new MatchRow("a", "old");
            final MatchRow second = new MatchRow("A", "old");
            final SQLException failure = new SQLException("verification failed");
            doReturn(List.of(new MatchRow("a", "changed"))).doThrow(failure).when(dao).list(anyCollection(), any(Condition.class));

            assertSame(failure, assertThrows(SQLException.class, () -> dao.batchRefresh(List.of(first, second), selection, 2)));
            assertEquals("old", first.getLabel());
            assertEquals("old", second.getLabel());
        }

        @Test
        void batchRefresh_duplicateDuringVerificationLeavesAllTargetsUnchanged() throws SQLException {
            final MatchRow exact = new MatchRow("a", "old");
            final MatchRow alias = new MatchRow("A", "keep");
            doReturn(List.of(new MatchRow("a", "changed")), List.of(new MatchRow("A", "one"), new MatchRow("A", "two"))).when(dao)
                    .list(anyCollection(), any(Condition.class));

            assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(exact, alias), selection, 2));

            assertEquals(new MatchRow("a", "old"), exact);
            assertEquals(new MatchRow("A", "keep"), alias);
            verify(dao, times(2)).list(anyCollection(), any(Condition.class));
        }

        @Test
        void batchRefresh_moreRowsThanDistinctInputIds_rejectsTheWholeResult() throws SQLException {
            final MatchRow target = new MatchRow("k", "old");
            doReturn(List.of(new MatchRow("K", "first"), new MatchRow("k", "second"))).when(dao).list(anyCollection(), any(Condition.class));

            assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(target, target), selection, 10));
            assertEquals("old", target.getLabel());
        }

        private <D extends CrudReadOps<MatchRow, String, ?>> D clearingSelectionOnClassLookup(final D targetDao, final List<String> live) {
            doAnswer(invocation -> {
                live.clear();
                return MatchRow.class;
            }).when(targetDao).targetEntityClass();
            return targetDao;
        }

        private <D extends CrudReadOps<MatchRow, String, ?>> D runningOnClassLookup(final D targetDao, final Runnable callback) {
            doAnswer(invocation -> {
                callback.run();
                return MatchRow.class;
            }).when(targetDao).targetEntityClass();
            return targetDao;
        }

        @Test
        void refresh_selectionClearedByTheEntityClassCallback_stillRefreshesTheRequestedProperties() throws SQLException {
            final List<String> live = new ArrayList<>(List.of("label"));
            clearingSelectionOnClassLookup(dao, live);
            doReturn(new MatchRow("a", "new")).when(dao).getOrNull(eq("a"), anyCollection());
            final MatchRow target = new MatchRow("a", "old");

            assertTrue(dao.refresh(target, live));

            assertTrue(live.isEmpty());
            assertEquals("new", target.getLabel());
            verify(dao).getOrNull(eq("a"), eq(new LinkedHashSet<>(List.of("label"))));
        }

        @Test
        void refresh_uncheckedTwin_usesTheSameSnapshot() {
            final UncheckedMatchRowDao unchecked = mock(UncheckedMatchRowDao.class, CALLS_REAL_METHODS);
            final List<String> live = new ArrayList<>(List.of("label"));
            clearingSelectionOnClassLookup(unchecked, live);
            doReturn(new MatchRow("a", "new")).when(unchecked).getOrNull(eq("a"), anyCollection());
            final MatchRow target = new MatchRow("a", "old");

            assertTrue(unchecked.refresh(target, live));
            assertEquals("new", target.getLabel());
        }

        @Test
        void batchRefresh_selectionClearedByTheEntityClassCallback_countsOnlyRealRefreshes() throws SQLException {
            final List<String> live = new ArrayList<>(List.of("label"));
            clearingSelectionOnClassLookup(dao, live);
            doReturn(List.of(new MatchRow("a", "new"))).when(dao).list(anyCollection(), any(Condition.class));
            final MatchRow target = new MatchRow("a", "old");

            assertEquals(1, dao.batchRefresh(List.of(target), live, 10));

            assertTrue(live.isEmpty());
            assertEquals("new", target.getLabel());
        }

        @Test
        void batchRefresh_emptyEntities_validatesTheNamesTheCallbackWouldHaveRemoved() {
            final List<String> live = new ArrayList<>(List.of("noSuchProperty"));
            clearingSelectionOnClassLookup(dao, live);

            assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), live, 10));

            final UncheckedMatchRowDao unchecked = mock(UncheckedMatchRowDao.class, CALLS_REAL_METHODS);
            final List<String> uncheckedLive = new ArrayList<>(List.of("noSuchProperty"));
            clearingSelectionOnClassLookup(unchecked, uncheckedLive);

            assertThrows(IllegalArgumentException.class, () -> unchecked.batchRefresh(List.of(), uncheckedLive, 10));
        }

        @Test
        void batchRefresh_entitiesClearedByTheEntityClassCallback_stillRefreshesEveryRequestedEntity() throws SQLException {
            final MatchRow first = new MatchRow("a", "old");
            final MatchRow second = new MatchRow("b", "old");
            final List<MatchRow> live = new ArrayList<>(List.of(first, second));
            runningOnClassLookup(dao, live::clear);
            doReturn(List.of(new MatchRow("a", "new a"), new MatchRow("b", "new b"))).when(dao).list(anyCollection(), any(Condition.class));

            assertEquals(2, dao.batchRefresh(live, selection, 10));

            assertTrue(live.isEmpty());
            assertEquals("new a", first.getLabel());
            assertEquals("new b", second.getLabel());
        }

        @Test
        void batchRefresh_entityReplacedByTheEntityClassCallback_refreshesOnlyTheRequestedEntities() {
            final UncheckedMatchRowDao unchecked = mock(UncheckedMatchRowDao.class, CALLS_REAL_METHODS);
            final MatchRow first = new MatchRow("a", "old");
            final MatchRow second = new MatchRow("b", "old");
            final MatchRow substitute = new MatchRow("b", "substitute");
            final List<MatchRow> live = new ArrayList<>(List.of(first, second));
            runningOnClassLookup(unchecked, () -> live.set(1, substitute));
            doReturn(List.of(new MatchRow("a", "new a"), new MatchRow("b", "new b"))).when(unchecked).list(anyCollection(), any(Condition.class));

            assertEquals(2, unchecked.batchRefresh(live, selection, 10));

            assertEquals(List.of(first, substitute), live);
            assertEquals("new a", first.getLabel());
            assertEquals("new b", second.getLabel());
            assertEquals("substitute", substitute.getLabel());
        }

        @Test
        void batchRefresh_snapshotKeepsTheNullElementCheck() throws SQLException {
            final List<MatchRow> withNull = new ArrayList<>(Arrays.asList(new MatchRow("a", "old"), null));
            doReturn(MatchRow.class).when(dao).targetEntityClass();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNull, selection, 10));
            assertEquals("An element of 'entities' cannot be null", failure.getMessage());
            verify(dao, never()).list(anyCollection(), any(Condition.class));
        }
    }

    // ==================== Database-Equal ID Integration (H2) ====================

    @Nested
    @Tag("integration")
    class DatabaseEqualIdIntegrationTests {
        private Connection keeper;
        private JdbcDataSource ds;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:crud_read_ops_db_equal_id_" + UUID.randomUUID());
            keeper = ds.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE dei_row(id VARCHAR_IGNORECASE(10) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO dei_row(id, name) VALUES('abc', 'first'), ('def', 'second')");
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

        private CrudDao<DeiRow, String, ?> deiDao(final boolean unchecked) {
            return unchecked ? JdbcUtil.createDao(UncheckedDeiRowDao.class, ds) : JdbcUtil.createDao(DeiRowDao.class, ds);
        }

        private List<String> ids(final List<DeiRow> rows) {
            return rows.stream().map(DeiRow::getId).sorted().toList();
        }

        private DeiRow stale(final String id) {
            final DeiRow row = new DeiRow();
            row.setId(id);
            row.setName("stale");
            return row;
        }

        private CustomerPayment payment(final int id, final String customer) {
            final CustomerPayment row = new CustomerPayment();
            row.setId(BigDecimal.valueOf(id));
            row.setCustomer(customer);
            row.setName("stale");
            return row;
        }

        private void useSwedishTextIds() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("DROP TABLE dei_row");
                stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE dei_row(id VARCHAR(20) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO dei_row VALUES('Y', 'stored'), ('Y1', 'first'), ('Y2', 'second'), ('def', 'other')");
            }
        }

        private long refreshQueryCount(final Statement stmt) throws SQLException {
            try (ResultSet stats = stmt.executeQuery("SELECT SUM(execution_count) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                    + "WHERE sql_statement ILIKE 'SELECT%DEI_ROW%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
                assertTrue(stats.next());
                final long queries = stats.getLong(1);
                assertTrue(queries > 0);
                return queries;
            }
        }

        @Test
        void batchRefreshMatchesBothEnumNamesOnACaseInsensitiveColumn() throws SQLException {
            final EnumRowDao dao = JdbcUtil.createDao(EnumRowDao.class, ds);
            final EnumRow alias = new EnumRow(Code.ABC, "stale");
            final EnumRow exact = new EnumRow(Code.abc, "stale");

            assertEquals(2, dao.batchRefresh(List.of(alias, exact), List.of("name")));
            assertEquals("first", alias.name);
            assertEquals("first", exact.name);
            assertSame(Code.ABC, alias.id);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchUpsertUsesColumnCollationToResolveEnumNames(final boolean caseSensitive) throws SQLException {
            if (caseSensitive) {
                try (Statement stmt = keeper.createStatement()) {
                    stmt.execute("ALTER TABLE dei_row ALTER COLUMN id VARCHAR(10)");
                }
            }

            final EnumRowDao dao = JdbcUtil.createDao(EnumRowDao.class, ds);
            final List<EnumRow> rows = dao.batchUpsert(List.of(new EnumRow(Code.abc, "exact"), new EnumRow(Code.ABC, "alias")));

            assertEquals(caseSensitive ? "exact" : "alias", dao.get(Code.abc).orElseThrow().name);
            assertEquals("alias", dao.get(Code.ABC).orElseThrow().name);
            if (caseSensitive) {
                assertSame(Code.ABC, rows.getLast().id);
            } else {
                assertSame(rows.getFirst(), rows.getLast());
                assertSame(Code.abc, rows.getLast().id);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aRowThatIdsOfTwoChunksMatchIsReturnedOnce(final boolean unchecked) throws SQLException {
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);

            assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), null, 1)));
            assertEquals(List.of("abc"), ids(dao.batchGet(List.of("ABC", "abc", "Abc"), List.of(), 1)));
            assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "id"), 1)));
            assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "ID"), 1)));
            assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 1)));
            assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 2)));
            assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"))));
            assertEquals(List.of("abc", "def"), ids(dao.batchGet(Arrays.asList("abc", "zzz", null, "def"), null, 1)));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void withoutTheIdSelectedTheRowIsReturnedOncePerChunk(final boolean unchecked) throws SQLException {
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);

            final List<DeiRow> rows = dao.batchGet(List.of("abc", "ABC"), List.of("name"), 1);

            assertEquals(List.of("first", "first"), rows.stream().map(DeiRow::getName).toList());
            assertEquals(1, dao.batchGet(List.of("abc", "ABC"), List.of("name"), 2).size());
        }

        @ParameterizedTest
        @CsvSource({ "false, 1", "true, 1", "false, 20", "true, 20" })
        void refreshCountsEveryMatchingInputEvenWhenSpellingsDiffer(final boolean unchecked, final int batchSize) throws SQLException {
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            final List<DeiRow> rows = List.of(stale("ABC"), stale("abc"), stale("ABC"), stale("missing"), stale("DeF"));
            assertEquals(4, dao.batchRefresh(rows, List.of("name"), batchSize));
            assertEquals(List.of("first", "first", "first", "stale", "second"), rows.stream().map(DeiRow::getName).toList());
            assertEquals(List.of("ABC", "abc", "ABC", "missing", "DeF"), rows.stream().map(DeiRow::getId).toList());

            assertEquals(4, dao.batchRefresh(rows, batchSize));
            assertEquals(List.of("abc", "abc", "abc", "missing", "def"), rows.stream().map(DeiRow::getId).toList());
        }

        @ParameterizedTest
        @CsvSource({ "false, SWEDISH, Y, Ü", "true, SWEDISH, Y, Ü", "false, DANISH, aa, å", "true, DANISH, æ, ä", "true, NORWEGIAN, aa, å",
                "true, FINNISH, v, w", "false, LITHUANIAN, i, y", "false, FINNISH, y, ű", "true, DANISH, aa, Ǻ" })
        void twoExactMatchesMustNotHideADuplicateUnderTheColumnCollation(final boolean unchecked, final String collation, final String first,
                final String second) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("DROP TABLE dei_row");
                stmt.execute("SET COLLATION " + collation + " STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE dei_row(id VARCHAR(20), name VARCHAR(20))");
                stmt.execute("INSERT INTO dei_row VALUES('" + first + "', 'first'), ('" + second + "', 'second')");
            }

            final List<DeiRow> targets = List.of(stale(first), stale(second));
            assertThrows(DuplicateResultException.class, () -> deiDao(unchecked).batchRefresh(targets, List.of("name"), 10));
            assertEquals(List.of("stale", "stale"), targets.stream().map(DeiRow::getName).toList());
        }

        @ParameterizedTest
        @CsvSource({ "false, 1", "true, 1", "false, 10", "true, 10" })
        void exactHitDoesNotHideAnAliasOutsideTheTextHints(final boolean unchecked, final int batchSize) throws SQLException {
            useSwedishTextIds();
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            for (final boolean backwards : List.of(false, true)) {
                final List<DeiRow> rows = List.of(stale("Y"), stale("missing"), stale("\u00dc"), stale("absent"), stale("\u00dc"), stale("def"));
                final List<DeiRow> input = backwards ? rows.reversed() : rows;
                assertEquals(List.of("Y", "def"), ids(dao.batchGet(input.stream().map(DeiRow::getId).toList(), batchSize)));

                assertEquals(4, dao.batchRefresh(input, List.of("name"), batchSize));
                assertEquals(List.of("stored", "stale", "stored", "stale", "stored", "other"), rows.stream().map(DeiRow::getName).toList());
                assertEquals(List.of("Y", "missing", "\u00dc", "absent", "\u00dc", "def"), rows.stream().map(DeiRow::getId).toList());

                assertEquals(4, dao.batchRefresh(input, batchSize));
                assertEquals(List.of("Y", "missing", "Y", "absent", "Y", "def"), rows.stream().map(DeiRow::getId).toList());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void hiddenAliasesRespectEveryPartOfACompositeId(final boolean unchecked) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:swedish_composite_" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE customer_amount(id DECIMAL(10,0), customer VARCHAR(8), name VARCHAR(20), PRIMARY KEY(id, customer))");
                stmt.execute("INSERT INTO customer_amount VALUES(1, 'Y', 'first'), (2, 'Y', 'second')");
                final CrudReadOps<CustomerPayment, PaymentKey, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedCustomerPaymentDao.class, source)
                        : JdbcUtil.createDao(CustomerPaymentDao.class, source);

                final List<CustomerPayment> rows = List.of(payment(1, "Y"), payment(1, "\u00dc"), payment(3, "\u00dc"), payment(2, "\u00dc"), payment(2, "Y"));
                assertEquals(4, dao.batchRefresh(rows, List.of("name"), 10));
                assertEquals(List.of("first", "first", "stale", "second", "second"), rows.stream().map(CustomerPayment::getName).toList());
                assertEquals(List.of("Y", "\u00dc", "\u00dc", "\u00dc", "Y"), rows.stream().map(CustomerPayment::getCustomer).toList());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aSingleUnrecognizedAliasDoesNotCauseOneQueryPerAbsentId(final boolean unchecked) throws SQLException {
            useSwedishTextIds();
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            try (Statement stmt = keeper.createStatement()) {
                final List<DeiRow> rows = new ArrayList<>();
                for (int i = 0; i < 64; i++) {
                    rows.add(stale(i == 47 ? "\u00dc" : "missing" + i));
                }
                stmt.execute("SET QUERY_STATISTICS TRUE");
                assertEquals(1, dao.batchRefresh(rows, List.of("name"), 64));
                assertEquals("stored", rows.get(47).getName());
                assertEquals(63, rows.stream().filter(row -> "stale".equals(row.getName())).count());
                assertTrue(refreshQueryCount(stmt) <= 13);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void plainTextMissesUseOneAdditionalGroupLookup(final boolean unchecked) throws SQLException {
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SET QUERY_STATISTICS TRUE");
                final List<DeiRow> rows = List.of(stale("abc"), stale("m1"), stale("m2"), stale("m3"), stale("m4"), stale("m5"));
                assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
                assertEquals(List.of("first", "stale", "stale", "stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
                assertEquals(2L, refreshQueryCount(stmt));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void refreshCombinesMissesAcrossBatchesButSkipsBatchesWithNoRows(final boolean unchecked) throws SQLException {
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SET QUERY_STATISTICS TRUE");
                final List<DeiRow> rows = List.of(stale("m1"), stale("m2"), stale("abc"), stale("m3"), stale("m4"), stale("def"), stale("abc"));
                assertEquals(3, dao.batchRefresh(rows, List.of("name"), 2));
                assertEquals(List.of("stale", "stale", "first", "stale", "stale", "second", "first"), rows.stream().map(DeiRow::getName).toList());
                assertEquals(4L, refreshQueryCount(stmt));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void combinedRefreshProbeCanFindAliasesFromBothBatches(final boolean unchecked) throws SQLException {
            useSwedishTextIds();
            final CrudReadOps<DeiRow, String, ?> dao = deiDao(unchecked);
            final List<DeiRow> rows = List.of(stale("\u00dc1"), stale("Y1"), stale("Y2"), stale("\u00dc2"), stale("\u00dc1"));
            final List<DeiRow> changed = new ArrayList<>();
            for (final DeiRow row : rows) {
                row.onNameChange = () -> changed.add(row);
            }
            assertEquals(5, dao.batchRefresh(rows, List.of("name"), 2));

            assertEquals(List.of(rows.get(0), rows.get(4), rows.get(1), rows.get(2), rows.get(3)), changed);
            assertEquals(List.of("first", "first", "second", "second", "first"), rows.stream().map(DeiRow::getName).toList());
            assertEquals(List.of("\u00dc1", "Y1", "Y2", "\u00dc2", "\u00dc1"), rows.stream().map(DeiRow::getId).toList());
            assertEquals(5, dao.batchRefresh(rows, 2));
            assertEquals(List.of("Y1", "Y1", "Y2", "Y2", "Y1"), rows.stream().map(DeiRow::getId).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void refreshChecksTheRemainingAliasEvenWhenTheLastBatchIsEmpty(final boolean unchecked) throws SQLException {
            useSwedishTextIds();

            final List<DeiRow> rows = List.of(stale("\u00dc"), stale("Y"), stale("missing"), stale("absent"));
            assertEquals(2, deiDao(unchecked).batchRefresh(rows, List.of("name"), 2));
            assertEquals(List.of("stored", "stored", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
            assertEquals("\u00dc", rows.getFirst().getId());
        }

        @Test
        void failureCheckingCombinedMissesLeavesEvenExactMatchesUntouched() throws SQLException {
            final DeiRowDao dao = Mockito.mock(DeiRowDao.class, Mockito.CALLS_REAL_METHODS);
            Mockito.doReturn(DeiRow.class).when(dao).targetEntityClass();
            final DeiRow first = stale("abc");
            final DeiRow second = stale("def");
            first.setName("first");
            second.setName("second");
            final SQLException failure = new SQLException("verification failed");
            Mockito.doAnswer(invocation -> {
                final Condition cond = invocation.getArgument(1);
                final List<Object> params = cond.parameters().stream().map(p -> p instanceof final DaoUtil.TypedParameter t ? t.value() : p).toList();
                if (List.of("abc", "m1").equals(params)) {
                    return List.of(first);
                } else if (List.of("m2", "def").equals(params)) {
                    return List.of(second);
                } else if (List.of("m1", "m2").equals(params)) {
                    throw failure;
                }
                throw new AssertionError("Unexpected refresh query parameters: " + params);
            }).when(dao).list(ArgumentMatchers.anyCollection(), ArgumentMatchers.any(Condition.class));

            final List<DeiRow> rows = List.of(stale("abc"), stale("m1"), stale("m2"), stale("def"));
            assertSame(failure, assertThrows(SQLException.class, () -> dao.batchRefresh(rows, List.of("name"), 2)));
            assertEquals(List.of("stale", "stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void combiningIotaAndGreekIotaMatchWithoutAlsoMatchingThePlainId(final boolean unchecked) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("INSERT INTO dei_row VALUES('a\u0345b', 'stored')");
            }

            final CrudDao<DeiRow, String, ?> dao = deiDao(unchecked);
            final DeiRow exact = stale("a\u0345b");
            final DeiRow alias = stale("a\u03b9b");
            final DeiRow plain = stale("ab");
            assertEquals(2, dao.batchRefresh(List.of(exact, alias, plain), List.of("name"), 10));
            assertEquals("stored", alias.getName());
            assertEquals("stale", plain.getName());

            for (final int batchSize : List.of(1, 10)) {
                alias.setName("updated" + batchSize);
                final List<DeiRow> saved = dao.batchUpsert(List.of(exact, alias), List.of("id"), batchSize);
                assertSame(saved.getFirst(), saved.getLast());
                assertEquals(alias.getName(), dao.getOrNull(exact.getId()).getName());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void refreshChecksAccentVariantsEvenWhenAnExactMatchIsPresent(final boolean unchecked) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:accent_refresh_" + UUID.randomUUID());

            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION ENGLISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE dei_row(id VARCHAR(20) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO dei_row VALUES('\u00e1bc', 'accent'), ('def', 'exact'), ('foo-bar', 'hyphen')");
                final CrudReadOps<DeiRow, String, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeiRowDao.class, source)
                        : JdbcUtil.createDao(DeiRowDao.class, source);

                final List<DeiRow> rows = List.of(stale("abc"), stale("\u00e1bc"), stale("a\u0301bc"), stale("missing"), stale("def"));
                assertEquals(4, dao.batchRefresh(rows, List.of("name"), 10));
                assertEquals(List.of("accent", "accent", "accent", "stale", "exact"), rows.stream().map(DeiRow::getName).toList());
                assertEquals("abc", rows.getFirst().getId());

                final DeiRow variant = stale("foobar");
                assertTrue(dao.refresh(variant, List.of("name")));
                variant.setName("stale");
                assertEquals(2, dao.batchRefresh(List.of(variant, stale("def"), stale("absent")), List.of("name"), 10));
                assertEquals("hyphen", variant.getName());

                final List<DeiRow> aliases = List.of(stale("foo-bar"), stale("foobar"), stale("foo bar"), stale("foo-bar"), stale("foo-bar"));
                assertEquals(5, dao.batchRefresh(aliases, List.of("name"), 10));
                assertEquals(Collections.nCopies(5, "hyphen"), aliases.stream().map(DeiRow::getName).toList());

                stmt.execute("INSERT INTO dei_row VALUES('c\u0153ur', 'heart'), ('\u00deing', 'thing')");
                final List<DeiRow> expanded = List.of(stale("c\u0153ur"), stale("coeur"), stale("\u00deing"), stale("Thing"), stale("de\tf"), stale("def"));
                assertEquals(6, dao.batchRefresh(expanded, List.of("name"), 10));
                assertEquals(List.of("heart", "heart", "thing", "thing", "exact", "exact"), expanded.stream().map(DeiRow::getName).toList());
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 20 })
        void refreshHandlesDifferentDecimalScalesAndCompositeRecordIds(final int batchSize) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE scaled_amount(id DECIMAL(10,3) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO scaled_amount VALUES(1.500, 'fee'), (2.000, 'tax')");
                stmt.execute("CREATE TABLE customer_amount(id DECIMAL(10,3), customer CHAR(6), name VARCHAR(20), PRIMARY KEY(id, customer))");
                stmt.execute("INSERT INTO customer_amount VALUES(1.500, 'abc', 'fee'), (1.500, 'def', 'tax')");
            }

            final PaymentDao payments = JdbcUtil.createDao(PaymentDao.class, ds);
            final Payment fee = new Payment();
            fee.setId(new BigDecimal("1.5"));
            final Payment tax = new Payment();
            tax.setId(new BigDecimal("2"));
            assertTrue(payments.refresh(fee, List.of("name")));
            fee.setName("old");
            assertEquals(2, payments.batchRefresh(List.of(tax, fee), List.of("name"), batchSize));
            assertEquals(new BigDecimal("1.5"), fee.getId());
            assertEquals("fee", fee.getName());
            assertEquals("tax", tax.getName());

            final CustomerPaymentDao customers = JdbcUtil.createDao(CustomerPaymentDao.class, ds);
            final CustomerPayment first = new CustomerPayment();
            first.setId(new BigDecimal("1.5"));
            first.setCustomer("abc");
            final CustomerPayment second = new CustomerPayment();
            second.setId(new BigDecimal("1.50"));
            second.setCustomer("def");
            assertEquals(2, customers.batchRefresh(List.of(first, second), List.of("name"), batchSize));
            assertEquals("fee", first.getName());
            assertEquals("tax", second.getName());
            assertEquals("def", second.getCustomer());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aSimilarSpellingDoesNotRefreshTheWrongCaseSensitiveId(final boolean unchecked) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("ALTER TABLE dei_row ALTER COLUMN id VARCHAR(10)");
                stmt.execute("INSERT INTO dei_row VALUES('Abc', 'another')");
            }
            final List<DeiRow> rows = List.of(stale("ABC"), stale("abc"), stale("Abc"), stale("a-bc"), stale("a bc"));
            assertEquals(2, deiDao(unchecked).batchRefresh(rows, List.of("name"), 20));
            assertEquals(List.of("stale", "first", "another", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void duplicateSpellingsAreRejectedBeforeAnyRefresh(final boolean unchecked) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("ALTER TABLE dei_row DROP PRIMARY KEY");
                stmt.execute("INSERT INTO dei_row VALUES('Abc', 'ambiguous')");
            }
            final List<DeiRow> rows = List.of(stale("def"), stale("abc"), stale("missing"));
            assertThrows(DuplicateResultException.class, () -> deiDao(unchecked).batchRefresh(rows, List.of("name"), 20));
            assertEquals(List.of("stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void refreshChecksForAmbiguousResultsWhenBatchGetIsOverridden(final boolean singleId) throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("ALTER TABLE dei_row DROP PRIMARY KEY");
                statement.execute("INSERT INTO dei_row VALUES('Abc', 'ambiguous')");
            }
            final DirectLookupDao dao = JdbcUtil.createDao(DirectLookupDao.class, ds);
            final List<DeiRow> rows = singleId ? List.of(stale("abc")) : List.of(stale("abc"), stale("ABC"));
            assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(rows, List.of("name"), 10));
            assertTrue(rows.stream().allMatch(row -> "stale".equals(row.getName())));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void countOfIdsInOneBatchCountsTheRowOnce(final boolean unchecked) throws SQLException {
            assertEquals(1, deiDao(unchecked).count(List.of("abc", "ABC")));
        }
    }

    // ==================== Handle Release VM Error Integration (H2) ====================

    @Nested
    @Tag("integration")
    class HandleReleaseVmErrorIntegrationTests {
        private final Error vmError = new OutOfMemoryError("free");
        private Blob blob;
        private FailingHandleDao dao;

        @BeforeEach
        void setUp() throws SQLException {
            blob = mock(Blob.class);
            doThrow(vmError).when(blob).free();
            HANDLE_RELEASE_BLOB.set(blob);
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:handle_release_vm_error");
            dao = JdbcUtil.createDao(FailingHandleDao.class, ds);
        }

        @AfterEach
        void tearDown() {
            HANDLE_RELEASE_BLOB.remove();
        }

        private void assertVmErrorIsPrimary(final Executable read) throws SQLException {
            assertSame(vmError, assertThrows(Throwable.class, read));
            assertArrayEquals(new Throwable[] { HANDLE_RELEASE_READ_FAILURE }, vmError.getSuppressed());
            verify(blob).free();
        }

        @Test
        void batchGet() throws SQLException {
            assertVmErrorIsPrimary(() -> dao.batchGet(List.of(1L)));
        }

        @Test
        void refresh() throws SQLException {
            assertVmErrorIsPrimary(() -> dao.refresh(new HandleDoc(1)));
        }

        @Test
        void batchRefresh() throws SQLException {
            assertVmErrorIsPrimary(() -> dao.batchRefresh(List.of(new HandleDoc(1))));
        }
    }

    // ==================== Blob Locator Delivery, Cache Bypass & Handle Cleanup ====================

    @Nested
    @Tag("integration")
    class BlobLocatorDeliveryAndCleanupTests {

        private DataSource singleBlobSource(final List<AtomicInteger> frees) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:blob_delivery_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE blob_locator_row (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('abc', X'010203')");
            }
            return trackBlobFrees(ds, frees);
        }

        private DataSource trackBlobFrees(final DataSource delegate, final List<AtomicInteger> freeCounts) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
                final Object result = invokeUnwrapping(delegate, method, args);
                if ("getConnection".equals(method.getName()) && result instanceof final Connection conn) {
                    return wrapConnection(conn, freeCounts);
                }
                return result;
            });
        }

        private Connection wrapConnection(final Connection delegate, final List<AtomicInteger> freeCounts) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                final Object result = invokeUnwrapping(delegate, method, args);
                if (result instanceof final PreparedStatement ps) {
                    return wrapPreparedStatement(ps, freeCounts);
                }
                return result;
            });
        }

        private PreparedStatement wrapPreparedStatement(final PreparedStatement delegate, final List<AtomicInteger> freeCounts) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                    (proxy, method, args) -> {
                        final Object result = invokeUnwrapping(delegate, method, args);
                        if (result instanceof final ResultSet rs) {
                            return wrapResultSet(rs, freeCounts);
                        }
                        return result;
                    });
        }

        private ResultSet wrapResultSet(final ResultSet delegate, final List<AtomicInteger> freeCounts) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
                final Object result = invokeUnwrapping(delegate, method, args);
                if (result instanceof final Blob blob) {
                    final AtomicInteger frees = new AtomicInteger();
                    freeCounts.add(frees);
                    return wrapBlob(blob, frees);
                }
                return result;
            });
        }

        // H2 supports no REF columns.
        private <T> T refProxy(final Class<T> type, final Object delegate) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
                if ("getRef".equals(method.getName())) {
                    return mock(java.sql.Ref.class);
                }
                final Object result = invokeUnwrapping(delegate, method, args);
                final Class<?> resultType = method.getReturnType();
                return resultType == Connection.class || resultType == PreparedStatement.class || resultType == ResultSet.class ? refProxy(resultType, result)
                        : result;
            }));
        }

        private Blob wrapBlob(final Blob delegate, final AtomicInteger frees) {
            return (Blob) Proxy.newProxyInstance(Blob.class.getClassLoader(), new Class<?>[] { Blob.class }, (proxy, method, args) -> {
                if ("free".equals(method.getName()) && (args == null || args.length == 0)) {
                    frees.incrementAndGet();
                }
                return invokeUnwrapping(delegate, method, args);
            });
        }

        private Object invokeUnwrapping(final Object target, final Method method, final Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getTargetException();
            }
        }

        @Test
        public void completedBatchesWithLocatorsBypassBothResultCaches() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource ds = singleBlobSource(frees);
            final CachedBlobDao cached = JdbcUtil.createDao(CachedBlobDao.class, ds);
            final List<String> ids = List.of("abc");
            final Blob first = cached.batchGet(ids).getFirst().payload;
            first.free();
            final Blob second = cached.batchGet(ids).getFirst().payload;
            assertNotSame(first, second);
            second.free();

            final BlobLocatorDao scoped = JdbcUtil.createDao(BlobLocatorDao.class, ds);
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final Blob a = scoped.batchGet(ids).getFirst().payload;
                a.free();
                final Blob b = scoped.batchGet(ids).getFirst().payload;
                assertNotSame(a, b);
                b.free();
            }
            assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        // The copy made for the scope's cache fails on a JDBC handle, so these reads failed in a scope only.
        @ParameterizedTest
        @ValueSource(strings = { "get", "getOrNull", "findFirst", "list", "findRow", "merged", "mapped", "pair", "nested" })
        public void beanReadsWithLocators_succeedInsideACacheScope(final String read) throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final BeanLocatorDao dao = JdbcUtil.createDao(BeanLocatorDao.class, singleBlobSource(frees));
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final Blob first = readLocator(dao, read);
                first.free();
                final Blob second = readLocator(dao, read);
                assertNotSame(first, second);
                second.free();
            }
            assertEquals(List.of(1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        private Blob readLocator(final BeanLocatorDao dao, final String read) throws SQLException {
            final Condition cond = Filters.eq("id", "abc");
            return switch (read) {
                case "get" -> dao.get("abc").get().payload;
                case "getOrNull" -> dao.getOrNull("abc").payload;
                case "findFirst" -> dao.findFirst(cond).get().payload;
                case "list" -> dao.list(cond).getFirst().payload;
                case "findRow" -> dao.findRow("abc").payload;
                case "merged" -> dao.listMerged().getFirst().payload;
                case "mapped" -> dao.listMapped().get("abc").payload;
                case "pair" -> dao.findPair("abc")._1.getFirst().payload;
                case "nested" -> dao.findOwner("abc").get().part.photo;
                default -> throw new IllegalArgumentException(read);
            };
        }

        @Test
        public void beanReadsWithLocators_areNotSharedByANoCopyCache() throws SQLException {
            final CachedBlobBeanDao dao = JdbcUtil.createDao(CachedBlobBeanDao.class, singleBlobSource(new ArrayList<>()));
            final Blob first = dao.get("abc").get().payload;
            first.free();
            // The next caller must not receive the freed locator from the cache.
            assertNotSame(first, dao.get("abc").get().payload);
        }

        @Test
        public void beanReadsWithoutALocator_areStillServedFromTheScopeCache() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:blob_bean_null_" + UUID.randomUUID());
            final BeanLocatorDao dao = JdbcUtil.createDao(BeanLocatorDao.class, ds);
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE blob_locator_row (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('abc', NULL)");
                assertNull(dao.get("abc").get().payload);
                assertEquals(1, dao.list(Filters.eq("id", "abc")).size());
                stmt.execute("DELETE FROM blob_locator_row");
                assertTrue(dao.get("abc").isPresent());
                assertEquals(1, dao.list(Filters.eq("id", "abc")).size());
            }
        }

        // A cache that copies nothing handed the next caller a stream read to its end, and the copy for a scope failed.
        @ParameterizedTest
        @ValueSource(strings = { "get", "getOrNull", "findFirst", "list", "batchGet", "optional", "dataset", "selectedDataset", "mapper", "reader",
                "readerDataset" })
        public void readsWithStreams_areNeverServedFromACache(final String read) throws Exception {
            final JdbcDataSource ds = streamSource("X'616263'", "'abc'");
            final CachedStreamDao dao = JdbcUtil.createDao(CachedStreamDao.class, ds);
            final CachedOptionalStreamDao optional = JdbcUtil.createDao(CachedOptionalStreamDao.class, ds);
            final CachedStreamIdDao ids = JdbcUtil.createDao(CachedStreamIdDao.class, ds);
            try (Connection keepOpen = ds.getConnection()) {
                for (int i = 0; i < 2; i++) {
                    assertEquals("abc", readStream(dao, optional, ids, read));
                }
                try (var scope = JdbcUtil.openDaoCacheScope()) {
                    for (int i = 0; i < 2; i++) {
                        assertEquals("abc", readStream(dao, optional, ids, read));
                    }
                }
            }
        }

        private String readStream(final CachedStreamDao dao, final CachedOptionalStreamDao optional, final CachedStreamIdDao ids, final String read)
                throws Exception {
            final Condition cond = Filters.eq("id", "abc");
            final Object stream = switch (read) {
                case "get" -> dao.get("abc").get().payload;
                case "getOrNull" -> dao.getOrNull("abc").payload;
                case "findFirst" -> dao.findFirst(cond).get().payload;
                case "list" -> dao.list(cond).getFirst().payload;
                case "batchGet" -> dao.batchGet(List.of("abc")).getFirst().payload;
                case "optional" -> optional.get("abc").get().payload.get();
                case "dataset" -> dao.query(cond).getColumn("payload").get(0);
                case "selectedDataset" -> dao.query(List.of("payload"), cond).getColumn(0).get(0);
                // Nothing in the declared types tells that the mapper returns streams.
                case "mapper" -> ids.list(List.of("payload"), cond, Jdbc.Columns.ColumnOne.GET_BINARY_STREAM).getFirst();
                case "reader" -> dao.list(cond).getFirst().note;
                case "readerDataset" -> dao.query(cond).getColumn("note").get(0);
                default -> throw new IllegalArgumentException(read);
            };
            return IOUtil.readAllToString(stream instanceof final InputStream in ? new InputStreamReader(in, StandardCharsets.UTF_8) : (Reader) stream);
        }

        @Test
        public void datasetsWithASqlReference_areNeverServedFromACache() throws SQLException {
            final JdbcDataSource ds = streamSource("NULL", "'abc'");
            final CachedRefDao dao = JdbcUtil.createDao(CachedRefDao.class, refProxy(DataSource.class, ds));
            final Condition cond = Filters.eq("id", "abc");
            assertNotSame(dao.query(cond), dao.query(cond));
            assertNotSame(dao.get("abc").get(), dao.get("abc").get());
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                // The copy made for the scope fails on a driver's Ref.
                assertNotNull(dao.query(cond).getColumn("payload").get(0));
            }
        }

        // A default method can return a handle or stream of its own in any container, or in a property of a bean.
        @ParameterizedTest
        @ValueSource(strings = { "list", "map", "mapKey", "erasedMapKey", "tuple", "triple", "entry", "array", "nested", "erased", "dataset", "erasedDataset",
                "blobs", "connection", "statement", "ref", "mapProperty", "mapKeyProperty", "nestedListProperty", "rawListProperty", "datasetProperty" })
        public void containersOfHandlesFromDefaultMethods_areNeverServedFromACache(final String kind) throws SQLException {
            final CachedContainerDao dao = JdbcUtil.createDao(CachedContainerDao.class, streamSource("NULL", "NULL"));
            assertNotSame(dao.read(kind), dao.read(kind));
        }

        @Test
        public void containersWithoutHandlesFromDefaultMethods_areStillServedFromTheCache() throws SQLException {
            final CachedContainerDao dao = JdbcUtil.createDao(CachedContainerDao.class, streamSource("NULL", "NULL"));
            for (final String kind : List.of("map", "nested", "erased", "dataset", "shelf")) {
                assertSame(dao.readPlain(kind), dao.readPlain(kind), kind);
            }
        }

        private JdbcDataSource streamSource(final String payload, final String note) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:stream_rows_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=10");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE stream_row (id VARCHAR(32), payload VARBINARY(32), note VARCHAR(32))");
                stmt.execute("INSERT INTO stream_row VALUES ('abc', " + payload + ", " + note + ")");
            }
            return ds;
        }

        @Test
        public void readsWithoutAStream_areStillServedFromTheCache() throws SQLException {
            final JdbcDataSource ds = streamSource("NULL", "NULL");
            final CachedStreamDao dao = JdbcUtil.createDao(CachedStreamDao.class, ds);
            final Condition cond = Filters.eq("id", "abc");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                final StreamRow row = dao.get("abc").get();
                final List<StreamRow> batch = dao.batchGet(List.of("abc"));
                final Dataset dataset = dao.query(cond);
                assertNull(row.payload);
                stmt.execute("DELETE FROM stream_row");
                assertSame(row, dao.get("abc").get());
                assertSame(batch, dao.batchGet(List.of("abc")));
                assertSame(dataset, dao.query(cond));
            }
        }

        // The merge keeps one handle per property of a merged entity, and @MergedById into an Optional one entity.
        @ParameterizedTest
        @CsvSource({ "merged,a,a,1", "mapped,a,a,1", "set,a,a,1", "optional,a,b,1", "merged,a,b,0", "mapped,a,b,0", "prefix,a,b,0", "prefixMap,a,b,0",
                "prefixOptional,a,b,1", "unique,a,b,2", "badKey,a,b,2" })
        public void mergedQuery_releasesOnlyTheHandlesItDoesNotReturn(final String read, final String first, final String second, final int released)
                throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:blob_merge_" + UUID.randomUUID());
            final List<AtomicInteger> frees = new ArrayList<>();
            final MergedLocatorDao dao = JdbcUtil.createDao(MergedLocatorDao.class, trackBlobFrees(ds, frees));
            final MergedPartDao parts = JdbcUtil.createDao(MergedPartDao.class, trackBlobFrees(ds, frees));
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE blob_locator_row (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('" + first + "', X'0102'), ('" + second + "', X'0304')");

                final List<Blob> returned = switch (read) {
                    case "merged" -> dao.listMerged().stream().map(it -> it.payload).toList();
                    case "mapped" -> dao.listMapped().values().stream().map(it -> it.payload).toList();
                    case "set" -> dao.setMerged().stream().map(it -> it.payload).toList();
                    case "optional" -> List.of(dao.firstMerged().get().payload);
                    case "prefix" -> parts.listParts().stream().map(it -> it.part.photo).toList();
                    case "prefixMap" -> parts.mapParts().values().stream().map(it -> it.part.photo).toList();
                    case "prefixOptional" -> List.of(parts.firstPart().get().part.photo);
                    case "unique" -> {
                        assertThrows(DuplicateResultException.class, dao::onlyMerged);
                        yield List.of();
                    }
                    default -> {
                        assertThrows(IllegalArgumentException.class, dao::mergedByMissingColumn); // The merge itself fails.
                        yield List.of();
                    }
                };

                assertEquals(2, frees.size());
                assertEquals(2 - released, returned.size());
                assertEquals(released, frees.stream().mapToInt(AtomicInteger::get).sum());
                assertTrue(frees.stream().allMatch(it -> it.get() <= 1));
                for (final Blob blob : returned) {
                    blob.free(); // A second call per handle would show that the returned one had been freed.
                }
                assertEquals(List.of(1, 1), frees.stream().map(AtomicInteger::get).toList());
            }
        }

        @Test
        public void failedScalarDeliveryReleasesOnlyOwnedMappersAndClassReads() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final RejectReadDao dao = JdbcUtil.createDao(RejectReadDao.class, singleBlobSource(frees));
            assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", "abc", Jdbc.Columns.ColumnOne.GET_BLOB));
            assertThrows(IllegalStateException.class, () -> dao.queryForUniqueNonNull("payload", "abc", Jdbc.Columns.ColumnOne.GET_BLOB));
            assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", Filters.eq("id", "abc"), Blob.class));
            assertThrows(IllegalStateException.class, () -> dao.queryForUniqueNonNull("payload", Filters.eq("id", "abc"), Blob.class));
            assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());

            final Blob loan = mock(Blob.class);
            assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", "abc", rs -> loan));
            verify(loan, never()).free();
        }

        @Test
        public void failedNullableScalarDelivery_releasesTheHandleOfClassReads() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final RejectValueReadDao dao = JdbcUtil.createDao(RejectValueReadDao.class, singleBlobSource(frees));
            assertThrows(IllegalStateException.class, () -> dao.queryForSingleValue("payload", Filters.eq("id", "abc"), Blob.class));
            assertThrows(IllegalStateException.class, () -> dao.queryForUniqueValue("payload", Filters.eq("id", "abc"), Blob.class));
            assertThrows(IllegalStateException.class, () -> dao.queryForSingleValue("payload", "abc", Blob.class));
            assertThrows(IllegalStateException.class, () -> dao.queryForUniqueValue("payload", "abc", Blob.class));
            assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        @Test
        public void builtInDatasetQuery_withLocatorCells_bypassesBothResultCaches() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource ds = singleBlobSource(frees);
            final Condition cond = Filters.eq("id", "abc");

            // A cached Dataset would hand the first caller's locator (which it may have freed) to the next one.
            final CachedBlobQueryDao cached = JdbcUtil.createDao(CachedBlobQueryDao.class, ds);
            final Blob first = (Blob) cached.query(cond).getColumn("payload").get(0);
            first.free();
            final Blob second = (Blob) cached.query(cond).getColumn("payload").get(0);
            assertNotSame(first, second);
            second.free();

            // The copy made for the scope's cache fails on a JDBC handle: the query itself used to fail.
            final BlobLocatorDao scoped = JdbcUtil.createDao(BlobLocatorDao.class, ds);
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final Blob a = (Blob) scoped.query(cond).getColumn("payload").get(0);
                a.free();
                final Blob b = (Blob) scoped.query(List.of("id", "payload"), cond).getColumn("payload").get(0);
                b.free();
                final Blob c = (Blob) scoped.query(cond).getColumn("payload").get(0);
                assertNotSame(a, c);
                c.free();
            }
            assertEquals(List.of(1, 1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        // A cell holding a collection must not cost a Dataset its place in the cache: it was read for a property that can hold
        // no JDBC handle, so it conceals none.
        @Test
        public void builtInDatasetQuery_withCollectionCellsAndNoHandleProperty_isServedFromTheScopeCache() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:tagged_row_" + UUID.randomUUID());
            final TaggedRowDao dao = JdbcUtil.createDao(TaggedRowDao.class, ds);

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE tagged_row (id VARCHAR(32), tags VARCHAR(64))");
                stmt.execute("INSERT INTO tagged_row VALUES ('abc', '[\"a\", \"b\"]')");

                assertEquals(List.of("a", "b"), dao.query(Filters.eq("id", "abc")).getColumn("tags").get(0));
                stmt.execute("DELETE FROM tagged_row");
                assertEquals(List.of("a", "b"), dao.query(Filters.eq("id", "abc")).getColumn("tags").get(0));
            }
        }

        // As above, although another property of the entity class can hold a handle: a Blob that is null or not selected, or an
        // Object with a plain value.
        @Test
        public void builtInDatasetQuery_withCollectionCellsBesideAHandleProperty_isServedFromTheScopeCache() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:tagged_blob_row_" + UUID.randomUUID());
            final TaggedBlobRowDao dao = JdbcUtil.createDao(TaggedBlobRowDao.class, ds);
            final Condition cond = Filters.eq("id", "abc");

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE tagged_blob_row (id VARCHAR(32), tags VARCHAR(64), extra INT, payload BLOB)");
                stmt.execute("INSERT INTO tagged_blob_row VALUES ('abc', '[\"a\", \"b\"]', 7, NULL)");

                assertEquals(List.of("a", "b"), dao.query(cond).getColumn("tags").get(0));
                assertEquals(List.of("a", "b"), dao.query(List.of("id", "tags"), cond).getColumn("tags").get(0));
                stmt.execute("DELETE FROM tagged_blob_row");
                assertEquals(List.of("a", "b"), dao.query(cond).getColumn("tags").get(0));
                assertEquals(List.of("a", "b"), dao.query(List.of("id", "tags"), cond).getColumn("tags").get(0));
            }
        }

        // No property of the entity class can hold a handle, but it types only the columns mapped to one. The caller can select
        // others, which are read as the driver returns them.
        @Test
        public void builtInDatasetQuery_withAnUnmappedColumn_isCachedOnlyWithoutAHandle() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:tagged_codes_" + UUID.randomUUID());
            final TaggedRowDao dao = JdbcUtil.createDao(TaggedRowDao.class, ds);
            final Condition cond = Filters.eq("id", "abc");

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE tagged_row (id VARCHAR(32), tags VARCHAR(64), codes INT ARRAY, note VARCHAR(32))");
                stmt.execute("INSERT INTO tagged_row VALUES ('abc', '[\"a\", \"b\"]', ARRAY[1, 2], 'first')");

                final java.sql.Array first = (java.sql.Array) dao.query(List.of("id", "codes"), cond).getColumn(1).get(0);
                final java.sql.Array second = (java.sql.Array) dao.query(List.of("id", "codes"), cond).getColumn(1).get(0);
                assertNotSame(first, second);
                first.free();
                second.free();

                assertEquals("first", dao.query(List.of("id", "note"), cond).getColumn(1).get(0));
                assertEquals(List.of("a", "b"), dao.query(List.of("id", "tags"), cond).getColumn("tags").get(0));
                stmt.execute("DELETE FROM tagged_row");
                assertEquals("first", dao.query(List.of("id", "note"), cond).getColumn(1).get(0));
                assertEquals(List.of("a", "b"), dao.query(List.of("id", "tags"), cond).getColumn("tags").get(0));
            }
        }

        // A label with the path of a joined bean's property is typed by that property, although the entity class has none of
        // that name: its containers conceal no handle, but it can be one itself.
        @Test
        public void builtInDatasetQuery_withAColumnOfAJoinedBean_isCachedOnlyWithoutAHandle() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:tagged_part_" + UUID.randomUUID());
            final PartOwnerDao dao = JdbcUtil.createDao(PartOwnerDao.class, ds);
            final Condition cond = Criteria.builder()
                    .join("part", Filters.expr("part.owner_id = part_owner.id"))
                    .where(Filters.eq("part_owner.id", "abc"))
                    .build();
            final List<String> tags = List.of("id", "part.tags");
            final List<String> photo = List.of("id", "part.photo");

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE part_owner (id VARCHAR(32))");
                stmt.execute("CREATE TABLE part (owner_id VARCHAR(32), tags VARCHAR(64), photo BLOB)");
                stmt.execute("INSERT INTO part_owner VALUES ('abc')");
                stmt.execute("INSERT INTO part VALUES ('abc', '[\"a\", \"b\"]', X'01')");

                final Object first = dao.query(photo, cond).getColumn("part.photo").get(0);
                assertTrue(first instanceof Blob);
                assertNotSame(first, dao.query(photo, cond).getColumn("part.photo").get(0));

                assertEquals(List.of("a", "b"), dao.query(tags, cond).getColumn("part.tags").get(0));
                stmt.execute("DELETE FROM part_owner");
                assertEquals(List.of("a", "b"), dao.query(tags, cond).getColumn("part.tags").get(0));
            }
        }

        // The target class names the container, which the library builds from the column's text.
        @Test
        public void nullableScalarRead_ofACollectionClass_isServedFromTheScopeCache() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:tagged_value_" + UUID.randomUUID());
            final TaggedRowDao dao = JdbcUtil.createDao(TaggedRowDao.class, ds);
            final Condition cond = Filters.eq("id", "abc");

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                stmt.execute("CREATE TABLE tagged_row (id VARCHAR(32), tags VARCHAR(64))");
                stmt.execute("INSERT INTO tagged_row VALUES ('abc', '[\"a\", \"b\"]')");

                assertEquals(List.of("a", "b"), dao.queryForSingleValue("tags", cond, List.class).orElseNull());
                assertEquals(List.of("a", "b"), dao.queryForUniqueValue("tags", cond, List.class).orElseNull());
                stmt.execute("DELETE FROM tagged_row");
                assertEquals(List.of("a", "b"), dao.queryForSingleValue("tags", cond, List.class).orElseNull());
                assertEquals(List.of("a", "b"), dao.queryForUniqueValue("tags", cond, List.class).orElseNull());
            }
        }

        @Test
        public void failedBuiltInDatasetDelivery_releasesTheHandlesOfItsCells() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final RejectValueReadDao dao = JdbcUtil.createDao(RejectValueReadDao.class, singleBlobSource(frees));
            assertThrows(IllegalStateException.class, () -> dao.query(Filters.eq("id", "abc")));
            assertThrows(IllegalStateException.class, () -> dao.query(List.of("payload"), Filters.eq("id", "abc")));
            assertEquals(List.of(1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        @Test
        public void failedInnerAndOuterBatchDeliveryReleaseMappedLocatorsOnce() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource ds = singleBlobSource(frees);
            final RejectReadDao dao = JdbcUtil.createDao(RejectReadDao.class, ds);
            final BlobLocatorRow target = new BlobLocatorRow();
            target.id = "abc";
            assertThrows(IllegalStateException.class, () -> dao.batchGet(List.of("abc")));
            assertThrows(IllegalStateException.class, () -> dao.batchRefresh(List.of(target), List.of("payload"), 100));
            assertThrows(IllegalStateException.class, () -> dao.refresh(target, List.of("payload")));
            final RejectBatchDao outer = JdbcUtil.createDao(RejectBatchDao.class, ds);
            assertThrows(IllegalStateException.class, () -> outer.batchGet(List.of("abc")));
            assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        // The rows were complete, so no read scope is left that could release their locators when the commit fails afterwards.
        @Test
        public void failedCommitOfABatchReleasesItsMappedLocatorsOnce() throws SQLException {
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource ds = failingCommitSource(singleBlobSource(frees));
            final TransactionalBatchDao dao = JdbcUtil.createDao(TransactionalBatchDao.class, ds);
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> dao.batchGet(List.of("abc"), null, 10));
            assertEquals("commit failed", failure.getCause().getMessage());

            // Inside a batch the enclosing read owns the rows of the list call, whose own commit fails.
            final TransactionalListDao nested = JdbcUtil.createDao(TransactionalListDao.class, ds);
            final BlobLocatorRow target = new BlobLocatorRow();
            target.id = "abc";
            assertThrows(UncheckedSQLException.class, () -> nested.batchGet(List.of("abc")));
            assertThrows(UncheckedSQLException.class, () -> nested.batchRefresh(List.of(target), List.of("payload"), 100));
            assertEquals(List.of(1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        private DataSource failingCommitSource(final DataSource delegate) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
                final Object result = invokeUnwrapping(delegate, method, args);
                if (!(result instanceof final Connection conn)) {
                    return result;
                }
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    if ("commit".equals(connMethod.getName())) {
                        throw new SQLException("commit failed");
                    }
                    return invokeUnwrapping(conn, connMethod, connArgs);
                });
            });
        }

        @Test
        public void batchGet_freesOwnedBlobsOnSingleBatchDuplicateAndIdLessMultiBatchFailure() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:blob_dup_cleanup_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE blob_locator_row (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('abc', X'010203'), ('abc', X'040506')");
            }
            final List<AtomicInteger> singleBatchFrees = new ArrayList<>();
            final BlobLocatorDao dao = JdbcUtil.createDao(BlobLocatorDao.class, trackBlobFrees(ds, singleBatchFrees));

            // Single-batch DuplicateResultException must explicitly invoke Blob.free() on every fetched Blob.
            assertThrows(DuplicateResultException.class, () -> dao.batchGet(List.of("abc")));
            assertEquals(2, singleBatchFrees.size());
            for (final AtomicInteger frees : singleBatchFrees) {
                assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on single-batch DuplicateResultException");
            }

            // Multi-batch ID-less selection failing on batch 2 must explicitly invoke Blob.free() on batch 1's and batch 2's Blobs.
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("DELETE FROM blob_locator_row");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('a', X'0102'), ('b', X'0304'), ('b', X'0506')");
            }
            final List<AtomicInteger> multiBatchFrees = new ArrayList<>();
            final DataSource trackedDs = trackBlobFrees(ds, multiBatchFrees);
            final BlobLocatorDao realDao = JdbcUtil.createDao(BlobLocatorDao.class, trackedDs);
            final BlobLocatorDao spyingDao = mock(BlobLocatorDao.class, CALLS_REAL_METHODS);
            doAnswer(inv -> {
                final Collection<String> sel = inv.getArgument(0);
                final Condition cond = inv.getArgument(1);
                return realDao.list(sel, cond);
            }).when(spyingDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));
            doReturn(BlobLocatorRow.class).when(spyingDao).targetEntityClass();
            doReturn(trackedDs).when(spyingDao).dataSource();

            assertThrows(DuplicateResultException.class, () -> spyingDao.batchGet(List.of("a", "b"), List.of("payload"), 1));
            assertEquals(3, multiBatchFrees.size());
            for (final AtomicInteger frees : multiBatchFrees) {
                assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on multi-batch ID-less failure");
            }
        }

        @Test
        @SuppressWarnings("deprecation")
        public void refreshImmutableRecordFreesBlobAndBatchRefreshFreesFailedBatchBlobs() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:blob_refresh_cleanup_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE blob_locator_row (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO blob_locator_row VALUES ('a', X'0102'), ('b', X'0304'), ('b', X'0506')");
                stmt.execute("CREATE TABLE immutable_blob_record (id VARCHAR(32), payload BLOB)");
                stmt.execute("INSERT INTO immutable_blob_record VALUES ('r1', X'0A0B')");
            }

            // refresh on immutable record must explicitly invoke Blob.free() before throwing UnsupportedOperationException.
            final List<AtomicInteger> refreshFrees = new ArrayList<>();
            final ImmutableBlobDao realImm = JdbcUtil.createDao(ImmutableBlobDao.class, trackBlobFrees(ds, refreshFrees));
            final ImmutableBlobDao spyImm = mock(ImmutableBlobDao.class, CALLS_REAL_METHODS);
            doReturn(ImmutableBlobRecord.class).when(spyImm).targetEntityClass();
            doAnswer(inv -> realImm.getOrNull(inv.getArgument(0), inv.getArgument(1))).when(spyImm).getOrNull(any(String.class), anyCollection());

            assertThrows(UnsupportedOperationException.class, () -> spyImm.refresh(new ImmutableBlobRecord("r1", null)));
            assertEquals(1, refreshFrees.size());
            assertEquals(1, refreshFrees.getFirst().get(), "Expected Blob.free() to be called explicitly on immutable record refresh");

            // batchRefresh must explicitly invoke Blob.free() on batch 1's and batch 2's Blobs when batch 2 throws DuplicateResultException.
            final List<AtomicInteger> batchRefreshFrees = new ArrayList<>();
            final DataSource trackedDs = trackBlobFrees(ds, batchRefreshFrees);
            final BlobLocatorDao realDup = JdbcUtil.createDao(BlobLocatorDao.class, trackedDs);
            final BlobLocatorDao spyDup = mock(BlobLocatorDao.class, CALLS_REAL_METHODS);
            doReturn(BlobLocatorRow.class).when(spyDup).targetEntityClass();
            doReturn(trackedDs).when(spyDup).dataSource();
            doAnswer(inv -> {
                final Collection<String> sel = inv.getArgument(0);
                final Condition cond = inv.getArgument(1);
                return realDup.list(sel, cond);
            }).when(spyDup).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

            final BlobLocatorRow rA = new BlobLocatorRow();
            rA.id = "a";
            final BlobLocatorRow rB = new BlobLocatorRow();
            rB.id = "b";
            assertThrows(DuplicateResultException.class, () -> spyDup.batchRefresh(List.of(rA, rB), List.of("id", "payload"), 1));
            assertEquals(3, batchRefreshFrees.size());
            for (final AtomicInteger frees : batchRefreshFrees) {
                assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on failed batchRefresh");
            }
        }
    }

    // ==================== batchGet Selection Snapshot & Projection Tracking ====================

    @Nested
    class BatchGetSelectionSnapshotTests {

        private JdbcDataSource database(final Connection[] keeper) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:batch_get_selection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper[0] = ds.getConnection();

            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_boxed (id BIGINT PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("CREATE TABLE bgs_prim (id BIGINT PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("CREATE TABLE bgs_code (code VARCHAR_IGNORECASE(20), line INT, name VARCHAR(20), PRIMARY KEY (code, line))");
                stmt.execute("INSERT INTO bgs_code VALUES ('abc', 0, 'row-0')");
                stmt.execute("CREATE TABLE bgs_pair (order_id BIGINT, line INT, name VARCHAR(20), PRIMARY KEY (order_id, line))");

                for (int i = 1; i <= 5; i++) {
                    stmt.execute("INSERT INTO bgs_boxed VALUES (" + i + ", 'row-" + i + "')");
                    stmt.execute("INSERT INTO bgs_prim VALUES (" + i + ", 'row-" + i + "')");
                    stmt.execute("INSERT INTO bgs_pair VALUES (7, " + i + ", 'row-" + i + "')");
                    stmt.execute("INSERT INTO bgs_pair VALUES (" + i + ", 7, 'row-" + i + "')");
                }
            }

            return ds;
        }

        private void close(final Connection keeper) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }

        @Test
        public void testBatchGet_CallbackChangingSelectionDuringRead_AllBatchesUseTheOriginalSelection() throws SQLException {
            final SnapshotItemDao dao = Mockito.mock(SnapshotItemDao.class, Mockito.CALLS_REAL_METHODS);
            Mockito.doReturn(SnapshotItem.class).when(dao).targetEntityClass();

            final List<String> selection = new ArrayList<>();
            final List<List<String>> selectedPerBatch = new ArrayList<>();

            Mockito.doAnswer(invocation -> {
                selection.add("name");
                return null;
            }).when(dao).dataSource();

            Mockito.doAnswer(invocation -> {
                final Collection<String> names = invocation.getArgument(0);
                final Condition cond = invocation.getArgument(1);
                selectedPerBatch.add(new ArrayList<>(names));
                final boolean readsId = names.isEmpty() || names.contains("id");
                final List<SnapshotItem> rows = new ArrayList<>();

                for (final Object param : cond.parameters()) {
                    final Object value = param instanceof final DaoUtil.TypedParameter typed ? typed.value() : param;
                    final SnapshotItem item = new SnapshotItem();
                    item.setId(readsId ? (Long) value : null);
                    item.setName("item-" + value);
                    rows.add(item);
                }

                return rows;
            }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

            final List<SnapshotItem> result = dao.batchGet(List.of(1L, 2L, 3L, 4L), selection, 2);

            assertEquals(List.of("item-1", "item-2", "item-3", "item-4"), result.stream().map(SnapshotItem::getName).toList());
            assertEquals(List.of(List.of(), List.of()), selectedPerBatch);
        }

        @ParameterizedTest
        @ValueSource(strings = { "scalar", "nonStringList", "mixedList" })
        void anInvalidForwardedSelectionCannotBeCastOrUsedForIdComparison(final String kind) throws SQLException {
            final SnapshotItemDao dao = Mockito.mock(SnapshotItemDao.class, Mockito.CALLS_REAL_METHODS);
            Mockito.doReturn(SnapshotItem.class).when(dao).targetEntityClass();
            final Object forwarded = switch (kind) {
                case "scalar" -> "invalid selection";
                case "nonStringList" -> List.of(123);
                default -> List.of("id", 123);
            };
            Mockito.doAnswer(invocation -> {
                final Object token = DaoUtil.claimForwardedArgumentObserver(dao, "SnapshotItemDao.list");
                DaoUtil.reportForwardedArgument(token, forwarded, true);
                return List.of(new SnapshotItem());
            }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
            assertEquals(2, dao.batchGet(List.of(1L, 2L), List.of("id"), 1).size());
            assertFalse(BatchProjection.isReading(dao));
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void forwardingOverridesDeduplicateCompleteIdsAcrossBatches(final boolean cache, final boolean unchecked) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
                final CrudDao<CodeRow, EntityId, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedForwardingCodeDao.class, ds)
                        : JdbcUtil.createDao(ForwardingCodeDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                final List<String> all = List.of("code", "line", "name");
                assertEquals(1, dao.batchGet(ids, all, 2).size());
                assertEquals(1, dao.batchGet(ids, all, 1).size());
                assertEquals(1, dao.batchGet(ids, 1).size());
                assertEquals(2, dao.batchGet(ids, List.of("code", "name"), 1).size());
                final List<EntityId> extended = new ArrayList<>(ids);
                extended.add(EntityId.of("code", "absent", "line", 0));
                assertEquals(List.of("row-0"), dao.batchGet(extended, all, 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void nestedBatchGetSharesOnlyTheMappedRowsItReturnsWithTheOuterRead() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final NestedCodeDao dao = JdbcUtil.createDao(NestedCodeDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertFalse(BatchProjection.isReading(dao));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aNestedListCacheHitCannotHideTheMappedIdsFromAnotherBatchGet(final boolean localCache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null;
                 Statement stmt = keeper[0].createStatement()) {
                final DelegatingCodeDao dao = JdbcUtil.createDao(DelegatingCodeDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(1, dao.batchGet(ids.subList(0, 1), 1).size());
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
                stmt.executeUpdate("UPDATE bgs_code SET name = 'changed'");
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
                final List<EntityId> extended = new ArrayList<>(ids);
                extended.add(EntityId.of("code", "absent", "line", 0));
                assertEquals(List.of("changed"), dao.batchGet(extended, 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anotherProxysWarmCacheCannotChangeTheResultOfBatchGet(final boolean localCache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                final CachedDelegate delegate = JdbcUtil.createDao(CachedDelegate.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                OtherProxyDao.DELEGATE.set(delegate);
                final OtherProxyDao dao = JdbcUtil.createDao(OtherProxyDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                for (final EntityId id : ids) {
                    assertEquals(1, delegate.batchGet(List.of(id), 1).size());
                }
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertEquals(1, dao.batchGet(ids.reversed(), 1).size());
                assertFalse(BatchProjection.isReading(dao));
            } finally {
                OtherProxyDao.DELEGATE.remove();
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void delegatedQueryUsesItsResolvedRowClassEvenWhenItsDaoTargetsAnotherTable(final boolean localCache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                final OtherEntityDao delegate = JdbcUtil.createDao(OtherEntityDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                CrossEntityDao.DELEGATE.set(delegate);
                final CrossEntityDao dao = JdbcUtil.createDao(CrossEntityDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(1, dao.batchGet(ids, 1).size());
                for (final EntityId id : ids) {
                    assertEquals(1, dao.batchGet(List.of(id), 1).size());
                }
                assertEquals(List.of("row-0"), dao.batchGet(ids.reversed(), 1).stream().map(row -> row.name).toList());
            } finally {
                CrossEntityDao.DELEGATE.remove();
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void oneShotIdColumnsAreConsumedOnceForBothTheKeyAndTheEntity() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final StreamIdDao dao = JdbcUtil.createDao(StreamIdDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                for (final int size : new int[] { 2, 1 }) {
                    assertEquals(List.of("abc"), dao.batchGet(ids, size).stream().map(row -> row.code).toList());
                    assertEquals(List.of("abc"), dao.batchGet(ids, List.of("code", "line", "name"), size).stream().map(row -> row.code).toList());
                }
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void clearingACollectionInAScalarOrCompositeIdCannotMergeDistinctRows(final boolean composite) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_lists (code VARCHAR(20), line INT, name VARCHAR(20), PRIMARY KEY (code, line))");
                stmt.execute("INSERT INTO bgs_lists VALUES ('[1]', 4, 'A'), ('[2]', 4, 'B')");
                if (composite) {
                    final ListKeyDao dao = JdbcUtil.createDao(ListKeyDao.class, ds);
                    final List<EntityId> ids = List.of(EntityId.of("code", List.of(1), "line", 4), EntityId.of("code", List.of(2), "line", 4));
                    final List<ListKeyRow> rows = dao.batchGet(ids, 1);
                    assertEquals(List.of("A", "B"), rows.stream().map(row -> row.name).toList());
                    rows.forEach(row -> assertTrue(row.code.isEmpty()));
                } else {
                    final SingleListKeyDao dao = JdbcUtil.createDao(SingleListKeyDao.class, ds);
                    final List<SingleListKeyRow> rows = dao.batchGet(List.of(List.of(1), List.of(2)), 1);
                    assertEquals(List.of("A", "B"), rows.stream().map(SingleListKeyRow::name).toList());
                    rows.forEach(row -> assertTrue(row.code().isEmpty()));
                }
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "builtin", "override", "builder" })
        void discardedLocatorsAreFreedWhileTheReturnedBlobRemainsReadable(final String mode) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_lobs (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB)");
                stmt.execute("INSERT INTO bgs_lobs VALUES ('abc', X'010203')");
                final CrudDao<LobRow, String, ?> dao = mode.equals("builtin") ? JdbcUtil.createDao(PlainLobDao.class, ds)
                        : JdbcUtil.createDao(LobDao.class, ds);
                final var transaction = JdbcUtil.beginTransaction(ds);
                try {
                    final List<LobRow> rows = dao.batchGet(List.of("abc", "ABC"), mode.equals("builder") ? List.of("code", "payload") : null, 1);
                    assertEquals(1, rows.size());
                    assertEquals(2, LobRow.READ.get().size());
                    assertEquals(3L, rows.getFirst().payload().length());
                    assertThrows(SQLException.class, () -> LobRow.READ.get().getLast().length());
                    rows.getFirst().payload().free();
                } finally {
                    transaction.rollback();
                }
            } finally {
                LobRow.READ.remove();
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "builtin", "selected", "builder" })
        void defaultTypeReadersReleaseOnlyDiscardedHolderLocators(final String mode) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_wrapped (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB, notes CLOB, extra BLOB, attachment BLOB)");
                stmt.execute("INSERT INTO bgs_wrapped VALUES ('abc', X'01', 'text', X'02', X'03')");
                final CrudDao<WrappedLobs, String, ?> dao = mode.equals("builder") ? JdbcUtil.createDao(BuilderLobDao.class, ds)
                        : JdbcUtil.createDao(WrappedLobDao.class, ds);
                final var transaction = JdbcUtil.beginTransaction(ds);
                try {
                    final List<String> names = mode.equals("selected") ? List.of("code", "payload", "notes", "extra", "attachment") : null;
                    final List<WrappedLobs> result = dao.batchGet(List.of("abc", "ABC"), names, 1);
                    assertEquals(1, result.size());
                    assertEquals(2, WrappedLobs.READ.get().size());
                    final WrappedLobs kept = result.getFirst();
                    final Locators dropped = WrappedLobs.READ.get().getLast();
                    assertEquals(1L, kept.payload().orElseThrow().length());
                    assertEquals("text", kept.notes().orElseNull().getSubString(1, 4));
                    assertEquals(1L, kept.extra().orElseNull().length());
                    assertEquals(1L, kept.attachment().value().length());
                    assertThrows(SQLException.class, () -> dropped.payload().length());
                    assertThrows(SQLException.class, () -> dropped.notes().length());
                    assertThrows(SQLException.class, () -> dropped.extra().length());
                    assertThrows(SQLException.class, () -> dropped.attachment().length());
                    kept.payload().orElseThrow().free();
                    kept.notes().orElseNull().free();
                    kept.extra().orElseNull().free();
                    kept.attachment().value().free();
                } finally {
                    transaction.rollback();
                }
            } finally {
                WrappedLobs.READ.remove();
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void materializedLobIdsAndValuesSurviveCrossBatchMatching() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_materialized (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB)");
                stmt.execute("INSERT INTO bgs_materialized VALUES ('abc', X'010203'), ('def', X'04')");
                final MaterializingDao dao = JdbcUtil.createDao(MaterializingDao.class, ds);
                final List<MaterializedRow> rows = dao.batchGet(List.of("abc", "ABC", "def"), 1);
                assertEquals(List.of("abc", "def"), rows.stream().map(MaterializedRow::code).toList());
                assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getFirst().payload());
                assertArrayEquals(new byte[] { 4 }, rows.getLast().payload());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void afterInvokeCanMoveALocatorToAnUnselectedOrNullProperty(final boolean selectBackup) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_move (code VARCHAR_IGNORECASE(20) PRIMARY KEY, name VARCHAR(20), source_lob BLOB, backup BLOB)");
                stmt.execute("INSERT INTO bgs_move VALUES ('abc', 'row', X'010203', NULL)");
                final MoveLobDao dao = JdbcUtil.createDao(MoveLobDao.class, ds);
                final var transaction = JdbcUtil.beginTransaction(ds);
                try {
                    final List<MovingRow> rows = dao.batchGet(List.of("abc", "ABC"), selectBackup ? null : List.of("code", "sourceLob"), 1);
                    assertEquals(1, rows.size());
                    assertEquals(2, MoveLob.READ.get().size());
                    assertNull(rows.getFirst().sourceLob);
                    final Blob retained = (Blob) rows.getFirst().backup;
                    assertEquals(3, retained.length());
                    assertThrows(SQLException.class, () -> MoveLob.READ.get().getLast().length());
                    retained.free();
                } finally {
                    transaction.rollback();
                }
            } finally {
                MoveLob.READ.remove();
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void onlyTheEffectiveHandleSelectionBypassesTheListCache(final boolean toggle, final boolean requestLob) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_move (code VARCHAR_IGNORECASE(20) PRIMARY KEY, name VARCHAR(20), source_lob BLOB, backup BLOB)");
                stmt.execute("INSERT INTO bgs_move VALUES ('abc', 'initial', NULL, NULL)");
                final var options = JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build();
                final ReadOnlyCrudDao<MovingRow, String, ?> dao = toggle ? JdbcUtil.createDao(ToggledLobDao.class, ds, options)
                        : JdbcUtil.createDao(ProjectedLobDao.class, ds, options);
                final List<String> names = requestLob ? List.of("code", "name", "sourceLob") : List.of("code", "name");
                final List<String> aliases = List.of("abc", "ABC");
                for (final String id : aliases) {
                    assertEquals("initial", dao.batchGet(List.of(id), names, 1).getFirst().name);
                }
                stmt.executeUpdate("UPDATE bgs_move SET name = 'changed'");
                final String expected = requestLob != toggle ? "changed" : "initial";
                assertEquals(List.of(expected), dao.batchGet(aliases, names, 1).stream().map(row -> row.name).toList());
                assertFalse(BatchProjection.isReading(dao));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void rawJsonIdsMatchAcrossEnumAndStringGettersInEitherOrder() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_json (code VARCHAR_IGNORECASE(20), month_name VARCHAR(20), PRIMARY KEY (code, month_name))");
                stmt.execute("INSERT INTO bgs_json VALUES ('\"MAY\"', '\"JUNE\"')");
                final JsonKeyDao dao = JdbcUtil.createDao(JsonKeyDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "\"may\"", "monthName", "\"JUNE\""),
                        EntityId.of("code", "\"MAY\"", "monthName", "\"JUNE\""));
                final List<JsonKey> expected = List.of(new JsonKey("\"MAY\"", "\"JUNE\""));
                assertEquals(expected, dao.batchGet(ids, 1));
                assertEquals(expected, dao.batchGet(ids.reversed(), 1));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void customStringAndDefaultIntegerGettersMatchTheSameCompositeId() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final MixedGetterDao dao = JdbcUtil.createDao(MixedGetterDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void inPlaceEditsOfBinaryIdsCannotMergeDistinctRows() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                stmt.execute("CREATE TABLE bgs_binary (id VARBINARY(1) PRIMARY KEY, name VARCHAR(20))");
                stmt.execute("INSERT INTO bgs_binary VALUES (X'01', 'first'), (X'02', 'second')");
                final BinaryDao dao = JdbcUtil.createDao(BinaryDao.class, ds);
                final List<BinaryRow> rows = dao.batchGet(List.of(new byte[] { 1 }, new byte[] { 2 }), 1);
                assertEquals(List.of("first", "second"), rows.stream().map(row -> row.name).toList());
                rows.forEach(row -> assertEquals(0, row.id[0]));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void unrelatedReadsCannotSupplyTheMissingPartOfAnIdAndFailuresRestoreTheScope() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final ExtraReadDao dao = JdbcUtil.createDao(ExtraReadDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertThrows(SQLException.class, () -> dao.batchGet(ids, 1));
                assertFalse(BatchProjection.isReading(dao));
                assertEquals(2, dao.batchGet(ids, List.of("code", "line", "name"), 1).size());
                assertFalse(BatchProjection.isReading(dao));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(ints = { 0, 1, 2 })
        void cacheCallbackCallingAnotherHandledListOverloadLeavesTheOuterReadAlone(final int arity) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                class ReentrantCache extends HashMap<String, Object> {
                    CachedListDao dao;
                    int calls;

                    @Override
                    public Object get(final Object key) {
                        if (calls++ == 0) {
                            switch (arity) {
                                case 0 -> dao.list();
                                case 1 -> dao.list(Filters.eq("line", 0));
                                default -> dao.list("name", Filters.eq("line", 0));
                            }
                        }
                        return super.get(key);
                    }
                }
                final ReentrantCache cache = new ReentrantCache();
                cache.dao = JdbcUtil.createDao(CachedListDao.class, ds, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap(cache)).build());
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(List.of("row-0"), cache.dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertTrue(cache.calls > 0);
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void afterInvokeCannotMergeDistinctIdsOrHideMatchesAcrossBatches(final boolean localCache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                final RedactedListDao distinct = JdbcUtil.createDao(RedactedListDao.class, ds);
                final List<BoxedRow> rows = distinct.batchGet(List.of(1L, 2L), 1);
                assertEquals(List.of("row-1", "row-2"), rows.stream().map(row -> row.name).toList());
                rows.forEach(row -> assertNull(row.id));
                assertFalse(BatchProjection.isReading(distinct));

                final RedactedCodeDao aliases = JdbcUtil.createDao(RedactedCodeDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertNull(aliases.batchGet(ids.subList(0, 1), 1).get(0).code);
                assertEquals(List.of("row-0"), aliases.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertFalse(BatchProjection.isReading(aliases));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void failingAfterInvokeReleasesBothTheObservationAndMappingScope() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final RejectingDao dao = JdbcUtil.createDao(RejectingDao.class, ds);
                final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.batchGet(List.of(1L, 2L), 1));
                assertEquals("rejected rows", failure.getMessage());
                assertFalse(BatchProjection.isReading(dao));
                assertNull(DaoUtil.claimForwardedArgumentObserver(dao, "RejectingDao.list"));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void externalCallsOnlyHandlerTracksIdsWhenBatchGetIsUnhandledAndPreservesCacheWhenHandled() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (Statement stmt = keeper[0].createStatement()) {
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));

                CountAndRedactIds.LIST_AFTER_CALLS.set(0);
                final ExternalOnlyListDao listOnly = JdbcUtil.createDao(ExternalOnlyListDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                assertNull(listOnly.batchGet(ids.subList(0, 1), 1).get(0).code);
                assertEquals(List.of("row-0"), listOnly.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertTrue(CountAndRedactIds.LIST_AFTER_CALLS.get() >= 3);
                assertFalse(BatchProjection.isReading(listOnly));

                CountAndRedactIds.LIST_AFTER_CALLS.set(0);
                final ExternalOnlyAllDao allMethods = JdbcUtil.createDao(ExternalOnlyAllDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                assertEquals(List.of("row-0"), allMethods.batchGet(ids.subList(0, 1), 1).stream().map(row -> row.name).toList());
                stmt.executeUpdate("UPDATE bgs_code SET name = 'changed'");
                assertEquals(List.of("row-0"), allMethods.batchGet(ids, 1).stream().map(row -> row.name).toList());
                assertEquals(0, CountAndRedactIds.LIST_AFTER_CALLS.get());
                assertFalse(BatchProjection.isReading(allMethods));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "scalar", "nonStringList", "mixedList" })
        void invalidSelectionFromBeforeInvokeReachesListValidationThroughRealProxy(final String kind) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                ReplaceWithInvalidSelection.replacement = switch (kind) {
                    case "scalar" -> "invalid selection";
                    case "nonStringList" -> List.of(123);
                    default -> List.of("id", 123);
                };
                ReplaceWithInvalidSelection.sawReadingInAfterInvoke = true;

                final InvalidSelectionDao dao = JdbcUtil.createDao(InvalidSelectionDao.class, ds);
                final ClassCastException failure = assertThrows(ClassCastException.class, () -> dao.batchGet(List.of(1L, 2L), List.of("id"), 1));
                assertFalse(ReplaceWithInvalidSelection.sawReadingInAfterInvoke);
                assertFalse(BatchProjection.isReading(dao));
                assertNull(DaoUtil.claimForwardedArgumentObserver(dao, "InvalidSelectionDao.list"));
                assertTrue(Stream.of(failure.getStackTrace())
                        .noneMatch(frame -> frame.getClassName().endsWith("DaoUtil") && "reportForwardedArgument".equals(frame.getMethodName())));
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        void annotatedListMatchesBothNonNullAndNullScalarIdsWhenTheColumnWasMapped() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final CompleteQueryDao dao = JdbcUtil.createDao(CompleteQueryDao.class, ds);
                final List<BoxedRow> rows = dao.batchGet(List.of(1L, 2L, 3L, 4L), List.of("id", "name"), 1);
                assertEquals(List.of("row-1", "row-3"), rows.stream().map(row -> row.name).toList());
                assertEquals(1L, rows.get(0).id);
                assertNull(rows.get(1).id);
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "set,false", "set,true", "redacted,false", "redacted,true", "replacement,false", "replacement,true", "annotated,false", "annotated,true" })
        void overriddenOrHandledReadsCannotMergeDistinctRowsByAnUnselectedOrRedactedId(final String kind, final boolean cache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
                final CrudDao<BoxedRow, Long, ?> dao = switch (kind) {
                    case "set" -> JdbcUtil.createDao(SetSelectionDao.class, ds);
                    case "redacted" -> JdbcUtil.createDao(RedactingDao.class, ds);
                    case "replacement" -> JdbcUtil.createDao(ReplacingDao.class, ds);
                    default -> JdbcUtil.createDao(AnnotatedListDao.class, ds);
                };
                assertEquals(List.of("row-1", "row-2"), dao.batchGet(List.of(1L, 2L), List.of("id", "name"), 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        public void testBatchGet_ReentrantListCallDoesNotConsumeTheOuterProjectionObservation() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final ReentrantHandledDao dao = JdbcUtil.createDao(ReentrantHandledDao.class, ds);
                assertEquals(List.of("row-1", "row-2"),
                        dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        public void testBatchGet_HandlerRestoringTheProjectionAfterTheCallCannotCauseFalseIdMatches() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try {
                final AfterRestoreHandledDao dao = JdbcUtil.createDao(AfterRestoreHandledDao.class, ds);
                assertEquals(List.of("row-1", "row-2"),
                        dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "derived,false", "derived,true", "restored,false", "restored,true" })
        public void testBatchGet_ProjectionDerivedOrRestoredByAnOverrideKeepsEveryRow(final String kind, final boolean cache) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
                final CrudDao<BoxedRow, Long, ?> dao = "derived".equals(kind) ? JdbcUtil.createDao(DerivedProjectionDao.class, ds)
                        : JdbcUtil.createDao(RestoredProjectionDao.class, ds);
                assertEquals(List.of("row-1", "row-2", "row-3"),
                        dao.batchGet(List.of(1L, 2L, 3L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
        void replacingTheListArgumentCannotCauseFalseIdMatches(final boolean cache, final boolean implicitSelection) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);
            try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
                final HandledDao dao = JdbcUtil.createDao(HandledDao.class, ds);
                final List<String> selection = implicitSelection ? null : List.of("id", "name");
                assertEquals(List.of("row-1", "row-2"), dao.batchGet(List.of(1L, 2L), selection, 1).stream().map(row -> row.name).toList());
                assertEquals(List.of("row-1", "row-2", "row-3"), dao.batchGet(List.of(1L, 2L, 3L), selection, 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        public void testBatchGet_zeroComponentOfSelectedCompositeKeyDoesNotDisableDeduplication() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);

            try {
                final CodeDao dao = JdbcUtil.createDao(CodeDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
                assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @Test
        public void testBatchGet_repeatedProjectionsWithInitializedIdsInCacheScope() throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);

            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final BoxedDao dao = JdbcUtil.createDao(BoxedDao.class, ds);
                final List<String> selection = List.of("id", "name");
                assertEquals(4, dao.batchGet(List.of(1L, 2L, 3L, 4L), selection, 2).size());
                assertEquals(5, dao.batchGet(List.of(1L, 2L, 3L, 4L, 5L), selection, 2).size());
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "boxed,false", "boxed,true", "unchecked,false", "unchecked,true", "primitive,false", "primitive,true" })
        public void testBatchGet_ListOverrideDroppingTheId_RowsOfEveryBatchAreKept(final String kind, final boolean cacheScope) throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);

            try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                final List<Long> ids = List.of(1L, 2L, 3L, 4L, 5L);
                final List<String> names = switch (kind) {
                    case "boxed" -> JdbcUtil.createDao(BoxedDao.class, ds)
                            .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                            .stream()
                            .map(row -> row.name)
                            .sorted()
                            .toList();
                    case "unchecked" -> JdbcUtil.createDao(UncheckedBoxedDao.class, ds)
                            .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                            .stream()
                            .map(row -> row.name)
                            .sorted()
                            .toList();
                    default -> JdbcUtil.createDao(PrimitiveDao.class, ds)
                            .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                            .stream()
                            .map(row -> row.name)
                            .sorted()
                            .toList();
                };

                assertEquals(ALL_SNAPSHOT_NAMES, names);
            } finally {
                close(keeper[0]);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "orderId,false", "orderId,true", "line,false", "line,true" })
        public void testBatchGet_ListOverrideDroppingACompositeIdPart_RowsOfEveryBatchAreKept(final String dropped, final boolean cacheScope)
                throws SQLException {
            final Connection[] keeper = new Connection[1];
            final JdbcDataSource ds = database(keeper);

            try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                final List<EntityId> ids = new ArrayList<>();
                for (int i = 1; i <= 5; i++) {
                    ids.add("orderId".equals(dropped) ? EntityId.of("orderId", (long) i, "line", 7) : EntityId.of("orderId", 7L, "line", i));
                }

                final CrudDao<PairRow, EntityId, ?> dao = "orderId".equals(dropped) ? JdbcUtil.createDao(PairWithoutOrderDao.class, ds)
                        : JdbcUtil.createDao(PairWithoutLineDao.class, ds);

                final List<String> names = dao.batchGet(ids, new ArrayList<>(List.of("orderId", "line", "name")), 2)
                        .stream()
                        .map(row -> row.name)
                        .sorted()
                        .toList();

                assertEquals(ALL_SNAPSHOT_NAMES, names);
            } finally {
                close(keeper[0]);
            }
        }
    }

    // ==================== Shared Fixtures ====================

    public static class RowKey {
        private Long tenantId;
        private Long rowId;
        private String name;

        public RowKey() {
        }

        public RowKey(final Long tenantId, final Long rowId, final String name) {
            this.tenantId = tenantId;
            this.rowId = rowId;
            this.name = name;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public record RowKeyRecord(Long tenantId, byte[] rowId, String name) {
    }

    interface IdAnnotatedCrudDao extends CrudDao<IdAnnotatedEntity, Long, IdAnnotatedCrudDao> {
    }

    static final class IdAnnotatedEntity {
        @Id
        private Long id;
        private String name;

        IdAnnotatedEntity() {
        }

        IdAnnotatedEntity(final Long id) {
            this.id = id;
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

    interface CompositeIdCrudDao extends CrudDao<CompositeIdEntity, CompositeId, CompositeIdCrudDao> {
    }

    static final class CompositeIdEntity {
        @Id
        private Long tenantId;
        @Id
        private Long rowId;

        CompositeIdEntity() {
        }

        CompositeIdEntity(final Long tenantId, final Long rowId) {
            this.tenantId = tenantId;
            this.rowId = rowId;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }
    }

    static final class CompositeId {
        private Long tenantId;
        private Long rowId;

        CompositeId() {
        }

        CompositeId(final Long tenantId, final Long rowId) {
            this.tenantId = tenantId;
            this.rowId = rowId;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }
    }

    public record CompositeIdRecord(Long tenantId, Long rowId) {
    }

    interface BinaryKeyCrudDao extends CrudDao<BinaryKeyEntity, BinaryKeyId, BinaryKeyCrudDao> {
    }

    static final class BinaryKeyEntity {
        @Id
        private Long tenantId;
        @Id
        private byte[] uid;

        BinaryKeyEntity() {
        }

        BinaryKeyEntity(final Long tenantId, final byte[] uid) {
            this.tenantId = tenantId;
            this.uid = uid;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public byte[] getUid() {
            return uid;
        }

        public void setUid(final byte[] uid) {
            this.uid = uid;
        }
    }

    static final class BinaryKeyId {
        private Long tenantId;
        private byte[] uid;

        BinaryKeyId() {
        }

        BinaryKeyId(final Long tenantId, final byte[] uid) {
            this.tenantId = tenantId;
            this.uid = uid;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public byte[] getUid() {
            return uid;
        }

        public void setUid(final byte[] uid) {
            this.uid = uid;
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof final BinaryKeyId other && Objects.equals(tenantId, other.tenantId) && Arrays.equals(uid, other.uid);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hashCode(tenantId) + Arrays.hashCode(uid);
        }
    }

    interface BinaryIdCrudDao extends CrudDao<BinaryIdEntity, byte[], BinaryIdCrudDao> {
    }

    static final class BinaryIdEntity {
        @Id
        private byte[] uid;

        BinaryIdEntity() {
        }

        BinaryIdEntity(final byte[] uid) {
            this.uid = uid;
        }

        public byte[] getUid() {
            return uid;
        }

        public void setUid(final byte[] uid) {
            this.uid = uid;
        }
    }

    @Data
    @Table(value = "refresh_row", nonColumnFields = { "note" })
    public static class RefreshRow {
        @Id
        private Long id;
        private String label;
        private String note;
        @NonColumn
        private String display;
    }

    interface RefreshDao extends ReadOnlyCrudDao<RefreshRow, Long, RefreshDao> {
    }

    interface UncheckedRefreshDao extends UncheckedReadOnlyCrudDao<RefreshRow, Long, UncheckedRefreshDao> {
    }

    interface WritableRowDao extends CrudDao<RefreshRow, Long, WritableRowDao> {
    }

    static class BaseEntity {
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

    static final class SubEntity extends BaseEntity {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    interface BaseEntityDao extends CrudDao<BaseEntity, Long, BaseEntityDao> {
    }

    public record NonBeanRecordKey(String value) {
    }

    public record BeanRecordKey(String value) {
    }

    @Table("non_bean_record_id_row")
    public static class NonBeanRecordIdRow {
        @Id
        private NonBeanRecordKey id;
        private String name;

        public NonBeanRecordKey getId() {
            return id;
        }

        public void setId(final NonBeanRecordKey id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface NonBeanRecordIdRowDao extends CrudDao<NonBeanRecordIdRow, Object, NonBeanRecordIdRowDao> {
    }

    public interface UncheckedNonBeanRecordIdRowDao extends UncheckedCrudDao<NonBeanRecordIdRow, Object, UncheckedNonBeanRecordIdRowDao> {
    }

    @Table("nullable_id_row")
    public static class NullableIdRow {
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

    public interface NullableIdRowDao extends CrudDao<NullableIdRow, Long, NullableIdRowDao> {
    }

    public interface UncheckedNullableIdRowDao extends UncheckedCrudDao<NullableIdRow, Long, UncheckedNullableIdRowDao> {
    }

    private interface DecimalDao extends ReadOnlyCrudDao<DecimalRow, BigDecimal, DecimalDao> {
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class DecimalRow {
        @Id
        private BigDecimal id;
        private String label;
    }

    private interface MatchRowDao extends ReadOnlyCrudDao<MatchRow, String, MatchRowDao> {
    }

    private interface UncheckedMatchRowDao extends UncheckedReadOnlyCrudDao<MatchRow, String, UncheckedMatchRowDao> {
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class MatchRow {
        @Id
        private String id;
        private String label;
    }

    @Table("dei_row")
    public static class DeiRow {
        @Id
        private String id;
        private String storedName;
        private transient Runnable onNameChange;

        public String getId() {
            return id;
        }

        public void setId(final String id) {
            this.id = id;
        }

        public String getName() {
            return storedName;
        }

        public void setName(final String name) {
            this.storedName = name;
            if (onNameChange != null) {
                onNameChange.run();
            }
        }
    }

    public interface DeiRowDao extends CrudDao<DeiRow, String, DeiRowDao> {
    }

    public interface UncheckedDeiRowDao extends UncheckedCrudDao<DeiRow, String, UncheckedDeiRowDao> {
    }

    public enum Code {
        abc, ABC {
            @Override
            public String toString() {
                return "alternate";
            }
        }
    }

    @Table("dei_row")
    public static class EnumRow {
        @Id
        public Code id;
        public String name;

        public EnumRow() {
        }

        EnumRow(final Code id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public interface EnumRowDao extends CrudDao<EnumRow, Code, EnumRowDao> {
    }

    public interface DirectLookupDao extends CrudDao<DeiRow, String, DirectLookupDao> {
        @Override
        default List<DeiRow> batchGet(final Collection<? extends String> ids, final Collection<String> columns, final int batchSize) throws SQLException {
            return list(columns, Filters.in("id", ids));
        }
    }

    @Table("scaled_amount")
    public static class Payment {
        @Id
        private BigDecimal id;
        private String name;

        public BigDecimal getId() {
            return id;
        }

        public void setId(final BigDecimal id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Table("customer_amount")
    public static class CustomerPayment extends Payment {
        @Id
        private String customer;

        public String getCustomer() {
            return customer;
        }

        public void setCustomer(final String customer) {
            this.customer = customer;
        }
    }

    public record PaymentKey(BigDecimal id, String customer) {
    }

    public interface PaymentDao extends CrudDao<Payment, BigDecimal, PaymentDao> {
    }

    public interface CustomerPaymentDao extends CrudDao<CustomerPayment, PaymentKey, CustomerPaymentDao> {
    }

    public interface UncheckedCustomerPaymentDao extends UncheckedCrudDao<CustomerPayment, PaymentKey, UncheckedCustomerPaymentDao> {
    }

    public static class HandleDoc {
        @Id
        public long id;
        public Blob content;

        public HandleDoc() {
        }

        HandleDoc(final long id) {
            this.id = id;
        }
    }

    public interface FailingHandleDao extends CrudDao<HandleDoc, Long, FailingHandleDao> {
        @Override
        default List<HandleDoc> list(final Collection<String> names, final Condition condition) throws SQLException {
            throw failAfterReadingARow();
        }

        @Override
        default HandleDoc getOrNull(final Long id, final Collection<String> names) throws SQLException {
            throw failAfterReadingARow();
        }

        private static SQLException failAfterReadingARow() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getLong(1)).thenReturn(1L);
            when(rs.getBlob(anyInt())).thenReturn(HANDLE_RELEASE_BLOB.get());
            Jdbc.BiRowMapper.to(HandleDoc.class).apply(rs, List.of("id", "content"));
            return HANDLE_RELEASE_READ_FAILURE;
        }
    }

    interface SnapshotItemDao extends CrudDao<SnapshotItem, Long, SnapshotItemDao> {
    }

    public static final class SnapshotItem {
        @Id
        private Long id;
        private String name;

        public SnapshotItem() {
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

    @Table(name = "bgs_boxed")
    public static final class BoxedRow {
        @Id
        public Long id = -1L;
        public String name;
    }

    @Table(name = "bgs_prim")
    public static final class PrimitiveRow {
        @Id
        public long id;
        public String name;
    }

    @Table(name = "bgs_pair")
    public static final class PairRow {
        @Id
        public Long orderId;
        @Id
        public int line;
        public String name;
    }

    @Table(name = "bgs_code")
    public static final class CodeRow {
        @Id
        public String code;
        @Id
        public int line;
        public String name;
    }

    public interface CodeDao extends CrudDao<CodeRow, EntityId, CodeDao> {
    }

    public interface ForwardingCodeDao extends CrudDao<CodeRow, EntityId, ForwardingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(CodeRow.class);
        }
    }

    public interface UncheckedForwardingCodeDao extends UncheckedCrudDao<CodeRow, EntityId, UncheckedForwardingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) {
            try {
                return List.copyOf(prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("code").to(CodeRow.class)));
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        }
    }

    @CacheResult(enabled = true, filter = { "list", "batchGet" })
    public interface DelegatingCodeDao extends ReadOnlyCrudDao<CodeRow, EntityId, DelegatingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return list(cond);
        }
    }

    public interface NestedCodeDao extends CrudDao<CodeRow, EntityId, NestedCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            if (names != null) {
                return prepareQuery(names, cond).list(CodeRow.class);
            }
            return batchGet(List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "missing", "line", 0)), List.of("code", "line", "name"), 1);
        }
    }

    @CacheResult(enabled = true, filter = "list")
    public interface CachedDelegate extends ReadOnlyCrudDao<CodeRow, EntityId, CachedDelegate> {
    }

    public interface OtherProxyDao extends CrudDao<CodeRow, EntityId, OtherProxyDao> {
        ThreadLocal<CachedDelegate> DELEGATE = new ThreadLocal<>();

        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return DELEGATE.get().list(names, cond);
        }
    }

    public interface CodeQueries<R> {
        @CacheResult(enabled = true)
        @Query("SELECT code, line, name FROM bgs_code WHERE {condition}")
        List<R> findCodes(@SqlFragment("condition") Condition cond) throws SQLException;
    }

    public interface OtherEntityDao extends ReadOnlyDao<BoxedRow, OtherEntityDao>, CodeQueries<CodeRow> {
    }

    public interface CrossEntityDao extends CrudDao<CodeRow, EntityId, CrossEntityDao> {
        ThreadLocal<OtherEntityDao> DELEGATE = new ThreadLocal<>();

        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return DELEGATE.get().findCodes(cond);
        }
    }

    public interface StreamIdDao extends CrudDao<CodeRow, EntityId, StreamIdDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final Jdbc.ColumnGetter<?> getter = names == null ? Jdbc.ColumnGetter.GET_CHARACTER_STREAM : Jdbc.ColumnGetter.GET_BINARY_STREAM;
            return prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().get("code", getter).to(CodeRow.class));
        }
    }

    @Table(name = "bgs_lists")
    public static final class ListKeyRow {
        @Id
        public List<Integer> code;
        @Id
        public int line;
        public String name;
    }

    public interface ListKeyDao extends CrudDao<ListKeyRow, EntityId, ListKeyDao> {
        @Override
        default List<ListKeyRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<ListKeyRow> rows = prepareQuery(names, cond).list(ListKeyRow.class);
            rows.forEach(row -> row.code.clear());
            return rows;
        }
    }

    @Table(name = "bgs_lists")
    public record SingleListKeyRow(@Id List<Integer> code, String name) {
    }

    public interface SingleListKeyDao extends CrudDao<SingleListKeyRow, Object, SingleListKeyDao> {
        @Override
        default List<SingleListKeyRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<SingleListKeyRow> rows = prepareQuery(names, cond).list(SingleListKeyRow.class);
            rows.forEach(row -> row.code().clear());
            return rows;
        }
    }

    @Table(name = "bgs_lobs")
    public record LobRow(@Id String code, Blob payload) {
        private static final ThreadLocal<List<Blob>> READ = ThreadLocal.withInitial(ArrayList::new);

        public LobRow {
            READ.get().add(payload);
        }
    }

    public interface PlainLobDao extends CrudDao<LobRow, String, PlainLobDao> {
    }

    public interface LobDao extends CrudDao<LobRow, String, LobDao> {
        @Override
        default List<LobRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return names == null ? prepareQuery(names, cond).list(LobRow.class)
                    : prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("code").to(LobRow.class));
        }
    }

    private record Locators(Blob payload, Clob notes, Blob extra, Blob attachment) {
    }

    @Table(name = "bgs_wrapped")
    public record WrappedLobs(@Id String code, java.util.Optional<Blob> payload, u.Optional<Clob> notes, u.Nullable<Blob> extra, Holder<Blob> attachment) {
        private static final ThreadLocal<List<Locators>> READ = ThreadLocal.withInitial(ArrayList::new);

        public WrappedLobs {
            READ.get().add(new Locators(payload.orElseThrow(), notes.orElseNull(), extra.orElseNull(), attachment.value()));
        }
    }

    public interface WrappedLobDao extends CrudDao<WrappedLobs, String, WrappedLobDao> {
    }

    public interface BuilderLobDao extends CrudDao<WrappedLobs, String, BuilderLobDao> {
        @Override
        default List<WrappedLobs> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().to(WrappedLobs.class));
        }
    }

    @Table(name = "bgs_materialized")
    public record MaterializedRow(@Id String code, byte[] payload) {
    }

    public interface MaterializingDao extends CrudDao<MaterializedRow, String, MaterializingDao> {
        @Override
        default List<MaterializedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(
                    Jdbc.BiRowMapper.builder().get("code", Jdbc.ColumnGetter.GET_CLOB).get("payload", Jdbc.ColumnGetter.GET_BLOB).to(MaterializedRow.class));
        }
    }

    @Table(name = "bgs_move")
    public static final class MovingRow {
        @Id
        public String code;
        public String name;
        public Blob sourceLob;
        public Object backup;
    }

    public static final class MoveLob implements Jdbc.Handler<DaoBase<?, ?>> {
        static final ThreadLocal<List<Blob>> READ = ThreadLocal.withInitial(ArrayList::new);

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            for (final Object item : (List<?>) result) {
                final MovingRow row = (MovingRow) item;
                READ.get().add(row.sourceLob);
                row.backup = row.sourceLob;
                row.sourceLob = null;
            }
        }
    }

    @Handler(impl = MoveLob.class, filter = "list")
    public interface MoveLobDao extends CrudDao<MovingRow, String, MoveLobDao> {
    }

    @CacheResult(enabled = true, filter = "list")
    public interface ProjectedLobDao extends ReadOnlyCrudDao<MovingRow, String, ProjectedLobDao> {
    }

    public static final class ToggleLob implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            args[0] = ((Collection<?>) args[0]).contains("sourceLob") ? List.of("code", "name") : List.of("code", "name", "sourceLob");
        }
    }

    @Handler(impl = ToggleLob.class, filter = "list")
    @CacheResult(enabled = true, filter = "list")
    public interface ToggledLobDao extends ReadOnlyCrudDao<MovingRow, String, ToggledLobDao> {
    }

    @Table(name = "bgs_json")
    public record JsonKey(@Id @JsonRawValue String code, @Id @JSONField(jsonDirect = true) String monthName) {
    }

    public interface JsonKeyDao extends CrudDao<JsonKey, EntityId, JsonKeyDao> {
        @Override
        default List<JsonKey> list(final Collection<String> names, final Condition cond) throws SQLException {
            final boolean convert = cond.parameters().stream().anyMatch(p -> "\"may\"".equals(p instanceof final DaoUtil.TypedParameter t ? t.value() : p));
            return convert
                    ? prepareQuery(names, cond)
                            .list(Jdbc.BiRowMapper.builder().get("code", (rs, i) -> Month.MAY).get("monthName", (rs, i) -> Month.JUNE).to(JsonKey.class))
                    : prepareQuery(names, cond).list(JsonKey.class);
        }
    }

    public interface MixedGetterDao extends CrudDao<CodeRow, EntityId, MixedGetterDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final boolean useString = cond.parameters()
                    .stream()
                    .anyMatch(p -> "ABC".equals(p instanceof final DaoUtil.TypedParameter typed ? typed.value() : p));
            return useString ? prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("line").to(CodeRow.class))
                    : prepareQuery(names, cond).list(CodeRow.class);
        }
    }

    @Table(name = "bgs_binary")
    public static final class BinaryRow {
        @Id
        public byte[] id;
        public String name;
    }

    public interface BinaryDao extends CrudDao<BinaryRow, byte[], BinaryDao> {
        @Override
        default List<BinaryRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<BinaryRow> rows = prepareQuery(names, cond).list(BinaryRow.class);
            rows.forEach(row -> row.id[0] = 0);
            return rows;
        }
    }

    public interface ExtraReadDao extends CrudDao<CodeRow, EntityId, ExtraReadDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            if (names == null) {
                throw new SQLException("failed override");
            }
            final List<CodeRow> partial = prepareQuery(List.of("code", "name"), cond).list(CodeRow.class);
            prepareQuery(names, cond).list(CodeRow.class);
            return partial;
        }
    }

    public static final class ObserveList implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
        }
    }

    public interface CachedListDao extends ReadOnlyCrudDao<CodeRow, EntityId, CachedListDao> {
        @Override
        @CacheResult(enabled = true)
        List<CodeRow> list(Collection<String> names, Condition cond) throws SQLException;

        @Handler(impl = ObserveList.class)
        default List<CodeRow> list() {
            return List.of();
        }

        @Override
        @Handler(impl = ObserveList.class)
        default List<CodeRow> list(final Condition cond) {
            return List.of();
        }

        @Override
        @Handler(impl = ObserveList.class)
        default List<CodeRow> list(final String name, final Condition cond) {
            return List.of();
        }
    }

    public static final class RedactIds implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            for (final Object row : (List<?>) result) {
                if (row instanceof final BoxedRow boxed) {
                    boxed.id = null;
                } else {
                    ((CodeRow) row).code = null;
                }
            }
        }
    }

    @Handler(impl = RedactIds.class, filter = "list")
    public interface RedactedListDao extends ReadOnlyCrudDao<BoxedRow, Long, RedactedListDao> {
    }

    @Handler(impl = RedactIds.class, filter = "list")
    @CacheResult(enabled = true, filter = "list")
    public interface RedactedCodeDao extends ReadOnlyCrudDao<CodeRow, EntityId, RedactedCodeDao> {
    }

    public static final class RejectRows implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            assertTrue(BatchProjection.isReading(proxy));
            throw new IllegalStateException("rejected rows");
        }
    }

    @Handler(impl = RejectRows.class, filter = "list")
    public interface RejectingDao extends CrudDao<BoxedRow, Long, RejectingDao> {
    }

    public static final class CountAndRedactIds implements Jdbc.Handler<DaoBase<?, ?>> {
        static final AtomicInteger LIST_AFTER_CALLS = new AtomicInteger();

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if ("list".equals(signature._1.getName())) {
                LIST_AFTER_CALLS.incrementAndGet();
                for (final Object row : (List<?>) result) {
                    ((CodeRow) row).code = null;
                }
            }
        }
    }

    @Handler(impl = CountAndRedactIds.class, filter = "list", externalCallsOnly = true)
    @CacheResult(enabled = true, filter = "list")
    public interface ExternalOnlyListDao extends ReadOnlyCrudDao<CodeRow, EntityId, ExternalOnlyListDao> {
    }

    @Handler(impl = CountAndRedactIds.class, filter = ".*", externalCallsOnly = true)
    @CacheResult(enabled = true, filter = "list")
    public interface ExternalOnlyAllDao extends ReadOnlyCrudDao<CodeRow, EntityId, ExternalOnlyAllDao> {
    }

    public static final class ReplaceWithInvalidSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        static volatile Object replacement;
        static volatile boolean sawReadingInAfterInvoke;

        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            args[0] = replacement;
        }

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            sawReadingInAfterInvoke = BatchProjection.isReading(proxy);
        }
    }

    @Handler(impl = ReplaceWithInvalidSelection.class, filter = "list")
    public interface InvalidSelectionDao extends CrudDao<BoxedRow, Long, InvalidSelectionDao> {
    }

    public static final class ReplaceSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition) {
                args[0] = List.of("name");
            }
        }
    }

    @Handler(impl = ReplaceSelection.class, filter = "list")
    public interface HandledDao extends CrudDao<BoxedRow, Long, HandledDao> {
    }

    public static final class ReplaceWithSet implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            final TreeSet<String> selection = new TreeSet<>((left, right) -> 0);
            selection.add("name");
            args[0] = selection;
        }
    }

    @Handler(impl = ReplaceWithSet.class, filter = "list")
    public interface SetSelectionDao extends CrudDao<BoxedRow, Long, SetSelectionDao> {
    }

    public interface RedactingDao extends CrudDao<BoxedRow, Long, RedactingDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<BoxedRow> rows = prepareQuery(names, cond).list(BoxedRow.class);
            rows.forEach(row -> row.id = null);
            return rows;
        }
    }

    public interface ReplacingDao extends CrudDao<BoxedRow, Long, ReplacingDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(BoxedRow.class).stream().map(row -> {
                final BoxedRow replacement = new BoxedRow();
                replacement.name = row.name;
                return replacement;
            }).toList();
        }
    }

    public interface CompleteQueryDao extends CrudDao<BoxedRow, Long, CompleteQueryDao> {
        @Override
        @Query("SELECT CASE WHEN id <= 2 THEN CAST(1 AS BIGINT) ELSE NULL END AS id, name FROM (SELECT {columns} FROM bgs_boxed) WHERE {condition}")
        List<BoxedRow> list(@SqlFragmentList("columns") Collection<String> names, @SqlFragment("condition") Condition cond) throws SQLException;
    }

    public interface AnnotatedListDao extends CrudDao<BoxedRow, Long, AnnotatedListDao> {
        @Override
        @Query("SELECT name FROM (SELECT {columns} FROM bgs_boxed) WHERE {condition}")
        List<BoxedRow> list(@SqlFragmentList("columns") Collection<String> names, @SqlFragment("condition") Condition cond) throws SQLException;
    }

    public static final class ReentrantReplaceSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        private static final ThreadLocal<Boolean> REENTERING = ThreadLocal.withInitial(() -> Boolean.FALSE);

        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof final Condition condition) {
                if (!Boolean.TRUE.equals(REENTERING.get())) {
                    REENTERING.set(Boolean.TRUE);
                    try {
                        ((ReadOps<?, ?>) proxy).list(List.of("id", "name"), condition);
                    } catch (final SQLException e) {
                        throw new UncheckedSQLException(e);
                    } finally {
                        REENTERING.set(Boolean.FALSE);
                    }
                }
                args[0] = List.of("name");
            }
        }
    }

    @Handler(impl = ReentrantReplaceSelection.class, filter = "list")
    public interface ReentrantHandledDao extends CrudDao<BoxedRow, Long, ReentrantHandledDao> {
    }

    public static final class RestoreInAfterInvoke implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition && args[0] instanceof final Collection<?> selection) {
                selection.remove("id");
            }
        }

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition && args[0] instanceof final Collection<?> selection) {
                @SuppressWarnings("unchecked")
                final Collection<String> strings = (Collection<String>) selection;
                if (!strings.contains("id")) {
                    strings.add("id");
                }
            }
        }
    }

    @Handler(impl = RestoreInAfterInvoke.class, filter = "list")
    public interface AfterRestoreHandledDao extends CrudDao<BoxedRow, Long, AfterRestoreHandledDao> {
    }

    public interface DerivedProjectionDao extends CrudDao<BoxedRow, Long, DerivedProjectionDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return prepareQuery(List.of("name"), cond).list(BoxedRow.class);
        }
    }

    public interface RestoredProjectionDao extends CrudDao<BoxedRow, Long, RestoredProjectionDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            final boolean removed = selectPropNames.remove("id");
            try {
                return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
            } finally {
                if (removed) {
                    selectPropNames.add("id");
                }
            }
        }
    }

    public interface BoxedDao extends CrudDao<BoxedRow, Long, BoxedDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("id");
            return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
        }
    }

    public interface UncheckedBoxedDao extends UncheckedCrudDao<BoxedRow, Long, UncheckedBoxedDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) {
            selectPropNames.remove("id");
            try {
                return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        }
    }

    public interface PrimitiveDao extends CrudDao<PrimitiveRow, Long, PrimitiveDao> {
        @Override
        default List<PrimitiveRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("id");
            return prepareQuery(selectPropNames, cond).list(PrimitiveRow.class);
        }
    }

    public interface PairWithoutOrderDao extends CrudDao<PairRow, EntityId, PairWithoutOrderDao> {
        @Override
        default List<PairRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("orderId");
            return prepareQuery(selectPropNames, cond).list(PairRow.class);
        }
    }

    public interface PairWithoutLineDao extends CrudDao<PairRow, EntityId, PairWithoutLineDao> {
        @Override
        default List<PairRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("line");
            return prepareQuery(selectPropNames, cond).list(PairRow.class);
        }
    }

    @Table(name = "comp_blob_row")
    public static class CompBlobRow {
        @Id
        public String code;
        @Id
        public int line;
        public String name;
        public Blob payload;
    }

    public static class TogglePayloadHandler implements Jdbc.Handler<DaoBase<?, ?>> {
        static final AtomicInteger CALL = new AtomicInteger();

        @Override
        public void beforeInvoke(final DaoBase<?, ?> dao, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (signature._1.getName().equals("list") && args.length == 2) {
                args[0] = CALL.getAndIncrement() == 0 ? List.of("code", "line", "name") : List.of("code", "line", "name", "payload");
            }
        }
    }

    @Handler(impl = TogglePayloadHandler.class, filter = "list")
    public interface CompBlobDao extends CrudDao<CompBlobRow, EntityId, CompBlobDao> {
    }

    public static class AddIdsHandler implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> dao, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (signature._1.getName().equals("list") && args.length == 2) {
                args[0] = List.of("code", "line", "name");
            }
        }
    }

    @Handler(impl = AddIdsHandler.class, filter = "list")
    public interface AddIdsDao extends CrudDao<CompBlobRow, EntityId, AddIdsDao> {
    }

    public interface DelegatingCompDao extends CrudDao<CompBlobRow, EntityId, DelegatingCompDao> {
        @Override
        default List<CompBlobRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return list(cond);
        }
    }

    @Table(name = "blob_locator_row")
    public static class BlobLocatorRow {
        @Id
        public String id;
        public Blob payload;
    }

    public interface BlobLocatorDao extends CrudDao<BlobLocatorRow, String, BlobLocatorDao> {
    }

    public interface BeanLocatorDao extends CrudDao<BlobLocatorRow, String, BeanLocatorDao> {
        @Query("SELECT * FROM blob_locator_row WHERE id = :id")
        BlobLocatorRow findRow(@Bind("id") String id) throws SQLException;

        @Query("SELECT * FROM blob_locator_row")
        @MergedById("id")
        List<BlobLocatorRow> listMerged() throws SQLException;

        @Query("SELECT * FROM blob_locator_row")
        @MappedByKey("id")
        Map<String, BlobLocatorRow> listMapped() throws SQLException;

        // The label names a property of the nested bean.
        @Query("SELECT id, payload AS \"part.photo\" FROM blob_locator_row WHERE id = :id")
        Optional<PartOwner> findOwner(@Bind("id") String id) throws SQLException;

        default Tuple2<List<BlobLocatorRow>, Integer> findPair(final String id) throws SQLException {
            return Tuple.of(list(Filters.eq("id", id)), 1);
        }
    }

    public interface MergedLocatorDao extends CrudDao<BlobLocatorRow, String, MergedLocatorDao> {
        @Query("SELECT * FROM blob_locator_row")
        @MergedById("id")
        List<BlobLocatorRow> listMerged() throws SQLException;

        @Query("SELECT * FROM blob_locator_row")
        @MergedById("id")
        Set<BlobLocatorRow> setMerged() throws SQLException;

        @Query("SELECT * FROM blob_locator_row")
        @MappedByKey("id")
        Map<String, BlobLocatorRow> listMapped() throws SQLException;

        @Query("SELECT * FROM blob_locator_row ORDER BY id")
        @MergedById("id")
        Optional<BlobLocatorRow> firstMerged() throws SQLException;

        @Query(value = "SELECT * FROM blob_locator_row", op = QueryOperation.findOnlyOne)
        @MergedById("id")
        Optional<BlobLocatorRow> onlyMerged() throws SQLException;

        @Query("SELECT payload FROM blob_locator_row")
        @MergedById("id")
        List<BlobLocatorRow> mergedByMissingColumn() throws SQLException;
    }

    public interface MergedPartDao extends CrudDao<PartOwner, String, MergedPartDao> {
        @Query("SELECT id, payload AS \"ph.photo\" FROM blob_locator_row")
        @MergedById("id")
        @PrefixFieldMapping("ph=part")
        List<PartOwner> listParts() throws SQLException;

        @Query("SELECT id, payload AS \"ph.photo\" FROM blob_locator_row")
        @MappedByKey("id")
        @PrefixFieldMapping("ph=part")
        Map<String, PartOwner> mapParts() throws SQLException;

        @Query("SELECT id, payload AS \"ph.photo\" FROM blob_locator_row ORDER BY id")
        @MergedById("id")
        @PrefixFieldMapping("ph=part")
        Optional<PartOwner> firstPart() throws SQLException;
    }

    public static class StreamRow {
        @Id
        public String id;
        public InputStream payload;
        public Reader note;
    }

    @Table(name = "stream_row")
    public static class OptionalStreamRow {
        @Id
        public String id;
        public java.util.Optional<InputStream> payload;
    }

    @CacheResult(filter = { "get", "getOrNull", "findFirst", "list", "batchGet", "query" })
    public interface CachedStreamDao extends NonUpdateCrudDao<StreamRow, String, CachedStreamDao> {
    }

    @Table(name = "stream_row")
    public static class RefRow {
        @Id
        public String id;
        public java.sql.Ref payload;
        public Object note;
    }

    @CacheResult(filter = { "get", "query" })
    public interface CachedRefDao extends NonUpdateCrudDao<RefRow, String, CachedRefDao> {
    }

    @Table(name = "stream_row")
    public static class StreamRowId {
        @Id
        public String id;
    }

    @CacheResult(filter = "list")
    public interface CachedStreamIdDao extends NonUpdateCrudDao<StreamRowId, String, CachedStreamIdDao> {
    }

    public static class Shelf {
        public Map<String, Blob> photos;
        public Map<StreamRow, String> notes;
        public List<List<StreamRow>> rows;
        @SuppressWarnings("rawtypes")
        public List others;
        public Dataset table;
    }

    public static class ConnectionHolder {
        public String id;
        public Connection connection;
    }

    public static class StatementHolder {
        public String id;
        public PreparedStatement statement;
    }

    public static class RefHolder {
        public String id;
        public java.sql.Ref ref;
    }

    @Table(name = "stream_row")
    @CacheResult(filter = "cached")
    public interface CachedContainerDao extends NonUpdateCrudDao<StreamRowId, String, CachedContainerDao> {
        // One method per declared type, since only a type that can hold a handle is inspected.
        default Object read(final String kind) {
            return switch (kind) {
                case "list" -> cachedList();
                case "map" -> cachedMap();
                case "mapKey" -> cachedMapKey();
                case "erasedMapKey" -> cachedErasedMapKey();
                case "tuple" -> cachedTuple();
                case "triple" -> cachedTriple();
                case "entry" -> cachedEntry();
                case "array" -> cachedArray();
                case "nested" -> cachedNested();
                case "erased" -> cachedErased(List.of("stream"));
                case "dataset" -> cachedDataset("stream");
                case "erasedDataset" -> cachedErased(List.of("dataset"));
                case "blobs" -> cachedBlobs();
                case "connection" -> cachedConnection();
                case "statement" -> cachedStatement();
                case "ref" -> cachedRef();
                default -> cachedShelf(kind);
            };
        }

        default Object readPlain(final String kind) {
            return switch (kind) {
                case "map" -> cachedPlainMap();
                case "nested" -> cachedPlainNested();
                case "erased" -> cachedErased(List.of("text"));
                case "dataset" -> cachedDataset("text");
                default -> cachedShelf("plain");
            };
        }

        private static InputStream stream() {
            return new java.io.ByteArrayInputStream(new byte[] { 1 });
        }

        private static Dataset dataset(final Object cell) {
            return Dataset.rows(List.of("cell"), List.of(List.of(cell)));
        }

        @CacheResult
        default List<InputStream> cachedList() {
            return new ArrayList<>(List.of(stream()));
        }

        @CacheResult
        default Map<String, InputStream> cachedMap() {
            return new HashMap<>(Map.of("a", stream()));
        }

        @CacheResult
        default Map<InputStream, String> cachedMapKey() {
            return new HashMap<>(Map.of(stream(), "a"));
        }

        @CacheResult
        default Map<Object, String> cachedErasedMapKey() {
            return new HashMap<>(Map.of(stream(), "a"));
        }

        @CacheResult
        default Tuple2<InputStream, String> cachedTuple() {
            return Tuple.of(stream(), "a");
        }

        @CacheResult
        default com.landawn.abacus.util.Triple<String, InputStream, String> cachedTriple() {
            return com.landawn.abacus.util.Triple.of("a", stream(), "b");
        }

        @CacheResult
        default Map.Entry<String, InputStream> cachedEntry() {
            return Map.entry("a", stream());
        }

        @CacheResult
        default InputStream[] cachedArray() {
            return new InputStream[] { stream() };
        }

        @CacheResult
        default List<Map<String, List<Reader>>> cachedNested() {
            return new ArrayList<>(List.of(Map.of("a", List.of(new java.io.StringReader("a")))));
        }

        @CacheResult
        default Object cachedErased(final List<String> kind) {
            return switch (kind.getFirst()) {
                case "stream" -> new ArrayList<>(List.of(stream()));
                case "dataset" -> dataset(stream());
                default -> new ArrayList<>(List.of("a"));
            };
        }

        @CacheResult
        default Dataset cachedDataset(final String kind) {
            return dataset("stream".equals(kind) ? stream() : "a");
        }

        @CacheResult
        default List<Blob> cachedBlobs() {
            return new ArrayList<>(List.of(mock(Blob.class)));
        }

        @CacheResult
        default ConnectionHolder cachedConnection() {
            final ConnectionHolder holder = new ConnectionHolder();
            holder.connection = mock(Connection.class);
            return holder;
        }

        @CacheResult
        default StatementHolder cachedStatement() {
            final StatementHolder holder = new StatementHolder();
            holder.statement = mock(PreparedStatement.class);
            return holder;
        }

        @CacheResult
        default RefHolder cachedRef() {
            final RefHolder holder = new RefHolder();
            holder.ref = mock(java.sql.Ref.class);
            return holder;
        }

        @CacheResult
        default Map<String, String> cachedPlainMap() {
            return new HashMap<>(Map.of("a", "b"));
        }

        @CacheResult
        default List<Map<String, List<Reader>>> cachedPlainNested() {
            return new ArrayList<>(List.of(Map.of("a", List.of())));
        }

        @CacheResult
        default Shelf cachedShelf(final String kind) {
            final Shelf shelf = new Shelf();
            final StreamRow row = new StreamRow();
            row.payload = "plain".equals(kind) ? null : stream();
            switch (kind) {
                case "mapProperty" -> shelf.photos = Map.of("a", mock(Blob.class));
                case "mapKeyProperty" -> shelf.notes = Map.of(row, "a");
                case "nestedListProperty" -> shelf.rows = List.of(List.of(row));
                case "rawListProperty" -> shelf.others = List.of(stream());
                case "datasetProperty" -> shelf.table = dataset(stream());
                case "plain" -> shelf.rows = List.of(List.of(row));
                default -> throw new IllegalArgumentException(kind);
            }
            return shelf;
        }
    }

    @CacheResult(filter = "get")
    public interface CachedOptionalStreamDao extends NonUpdateCrudDao<OptionalStreamRow, String, CachedOptionalStreamDao> {
    }

    @CacheResult(filter = "get")
    public interface CachedBlobBeanDao extends NonUpdateCrudDao<BlobLocatorRow, String, CachedBlobBeanDao> {
    }

    public static class TaggedRow {
        @Id
        public String id;
        public List<String> tags;
    }

    public interface TaggedRowDao extends CrudDao<TaggedRow, String, TaggedRowDao> {
    }

    public static class Part {
        public List<String> tags;
        public Blob photo;
    }

    public static class PartOwner {
        @Id
        public String id;
        public Part part;
    }

    public interface PartOwnerDao extends CrudDao<PartOwner, String, PartOwnerDao> {
    }

    public static class TaggedBlobRow {
        @Id
        public String id;
        public List<String> tags;
        public Object extra;
        public Blob payload;
    }

    public interface TaggedBlobRowDao extends CrudDao<TaggedBlobRow, String, TaggedBlobRowDao> {
    }

    @CacheResult(filter = "batchGet")
    public interface CachedBlobDao extends NonUpdateCrudDao<BlobLocatorRow, String, CachedBlobDao> {
    }

    @CacheResult(filter = "query")
    public interface CachedBlobQueryDao extends NonUpdateCrudDao<BlobLocatorRow, String, CachedBlobQueryDao> {
    }

    public static class RejectDelivery implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (result != null) {
                if (result instanceof final List<?> rows) {
                    rows.clear(); // Failure cleanup must already have captured the original identities.
                }
                throw new IllegalStateException("Rejected " + signature._1.getName());
            }
        }
    }

    @Handler(impl = RejectDelivery.class, filter = { "list", "getOrNull", "queryForSingleNonNull", "queryForUniqueNonNull" })
    public interface RejectReadDao extends CrudDao<BlobLocatorRow, String, RejectReadDao> {
    }

    @Handler(impl = RejectDelivery.class, filter = { "queryForSingleValue", "queryForUniqueValue", "query" })
    public interface RejectValueReadDao extends CrudDao<BlobLocatorRow, String, RejectValueReadDao> {
    }

    @Handler(impl = RejectDelivery.class, filter = "batchGet", externalCallsOnly = true)
    public interface RejectBatchDao extends CrudDao<BlobLocatorRow, String, RejectBatchDao> {
    }

    public interface TransactionalBatchDao extends CrudDao<BlobLocatorRow, String, TransactionalBatchDao> {
        @Override
        @Transactional
        default List<BlobLocatorRow> batchGet(final Collection<? extends String> ids, final Collection<String> selectPropNames, final int batchSize)
                throws SQLException {
            return CrudDao.super.batchGet(ids, selectPropNames, batchSize);
        }
    }

    public interface TransactionalListDao extends CrudDao<BlobLocatorRow, String, TransactionalListDao> {
        @Override
        @Transactional
        List<BlobLocatorRow> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    public record ImmutableBlobRecord(@Id String id, Blob payload) {
    }

    public interface ImmutableBlobDao extends CrudDao<ImmutableBlobRecord, String, ImmutableBlobDao> {
    }

    public record CompKeyRecord(Long tenantId, Long itemId) {
    }

    public static class RecordCompEntity {
        @Id
        private Long tenantId;
        @Id
        private Long itemId;
        private String name;

        public RecordCompEntity() {
        }

        public RecordCompEntity(final Long tenantId, final Long itemId, final String name) {
            this.tenantId = tenantId;
            this.itemId = itemId;
            this.name = name;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface RecordCompositeCrudDao extends CrudDao<RecordCompEntity, CompKeyRecord, RecordCompositeCrudDao> {
        @Override
        default List<RecordCompEntity> batchGet(final Collection<? extends CompKeyRecord> ids, final Collection<String> selectPropNames, final int batchSize)
                throws SQLException {
            // Typed iteration would immediately throw ClassCastException if batchRefresh ever passed Seid instances here.
            for (final CompKeyRecord key : ids) {
                assertNotNull(key);
            }
            throw new AssertionError("batchRefresh must query via list(selectPropNames, condition) rather than batchGet");
        }
    }

    @Table("uri_key_item")
    public static class UriKeyEntity {
        @Id
        private URI id;
        private String label;

        public UriKeyEntity() {
        }

        public UriKeyEntity(final URI id, final String label) {
            this.id = id;
            this.label = label;
        }

        public URI getId() {
            return id;
        }

        public void setId(final URI id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public interface UriKeyCrudDao extends CrudDao<UriKeyEntity, URI, UriKeyCrudDao> {
    }

    public static class RefreshItem {
        @Id
        public Long id;
        public String code;
        public String name;

        public RefreshItem() {
        }

        public RefreshItem(final Long id, final String code, final String name) {
            this.id = id;
            this.code = code;
            this.name = name;
        }
    }

    interface RefreshItemDao extends CrudDao<RefreshItem, Long, RefreshItemDao> {
    }

    public static class BigDecimalIdItem {
        @Id
        public BigDecimal id;
        public String label;

        public BigDecimalIdItem() {
        }

        public BigDecimalIdItem(final BigDecimal id, final String label) {
            this.id = id;
            this.label = label;
        }
    }

    interface BigDecimalIdItemDao extends CrudDao<BigDecimalIdItem, BigDecimal, BigDecimalIdItemDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchGet_ForwardedSelectionValidationWithHandlesAndNonStringOrNullElements() throws SQLException {
        final CompBlobDao dao = mock(CompBlobDao.class, CALLS_REAL_METHODS);
        doReturn(CompBlobRow.class).when(dao).targetEntityClass();

        final EntityId k1 = EntityId.of("code", "a", "line", 1);
        final EntityId k2 = EntityId.of("code", "b", "line", 2);
        final AtomicInteger callCount = new AtomicInteger();

        doAnswer(inv -> {
            final Object token = DaoUtil.claimForwardedArgumentObserver(dao, "CompBlobDao.list");
            assertNotNull(token);
            if (callCount.getAndIncrement() == 0) {
                // Non-String element marks effectiveSelection invalid (validSelection == false)
                DaoUtil.reportForwardedArgument(token, List.of(123), false);
            } else {
                // Null element is allowed by allStringsOrNull while excluding handle columns (mayReadHandles == false)
                DaoUtil.reportForwardedArgument(token, Arrays.asList("code", null), false);
            }
            final CompBlobRow row = new CompBlobRow();
            row.code = callCount.get() == 1 ? "a" : "b";
            row.line = callCount.get();
            return List.of(row);
        }).when(dao).list(anyCollection(), any(Condition.class));

        final List<CompBlobRow> rows = dao.batchGet(List.of(k1, k2), List.of("code", "line", "name"), 1);
        assertEquals(2, rows.size());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchRefresh_BigDecimalUnexpectedReturnedKeyTriggersVerifyAllWithoutPendingQueue() throws SQLException {
        final BigDecimalIdItemDao dao = mock(BigDecimalIdItemDao.class, CALLS_REAL_METHODS);
        doReturn(BigDecimalIdItem.class).when(dao).targetEntityClass();

        final BigDecimalIdItem first = new BigDecimalIdItem(new BigDecimal("1.0"), "old1");
        final BigDecimalIdItem second = new BigDecimalIdItem(new BigDecimal("2.0"), "old2");
        final AtomicInteger queryCount = new AtomicInteger();

        doAnswer(inv -> {
            final int call = queryCount.getAndIncrement();
            if (call == 0) {
                // Batch query returns a BigDecimal outside the requested hints -> verifyAll=true while pending==null
                return List.of(new BigDecimalIdItem(new BigDecimal("99.0"), "other"));
            } else if (call == 1) {
                return List.of(new BigDecimalIdItem(new BigDecimal("1.00"), "fresh1"));
            } else {
                return List.of(new BigDecimalIdItem(new BigDecimal("2.00"), "fresh2"));
            }
        }).when(dao).list(anyCollection(), any(Condition.class));

        final int refreshed = dao.batchRefresh(List.of(first, second), List.of("label"), 10);

        assertEquals(2, refreshed);
        assertEquals("fresh1", first.label);
        assertEquals("fresh2", second.label);
        assertEquals(3, queryCount.get());
    }
}
