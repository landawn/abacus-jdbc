package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.u.Optional;

/**
 * Regression tests for the default methods of {@link CrudReadOps}: {@code get} wrapping, {@code notExists},
 * and the id-chunking / de-duplication / duplicate-row detection of {@code batchGet} and {@code count(ids)}.
 */
public class CrudReadOpsTest extends TestBase {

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

    // batchGet/count(ids) de-duplicate composite ids by the declared id properties their condition matches on: an EntityId key,
    // a Map entry or a bean property beyond them does not make two ids of one row distinct; values compare by content.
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

    private static IdAnnotatedCrudDao newDao() {
        final IdAnnotatedCrudDao dao = Mockito.mock(IdAnnotatedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(IdAnnotatedEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    // The parameters of a chunk condition, unwrapped: its id values are bound with their property types (DaoUtil.TypedParameter).
    private static List<Object> idParams(final Condition cond) {
        final List<Object> result = new ArrayList<>();

        for (final Object param : cond.parameters()) {
            result.add(param instanceof final DaoUtil.TypedParameter typedParameter ? typedParameter.value() : param);
        }

        return result;
    }

    // Stubs list(selectPropNames, cond) to return one entity per id carried by the chunk condition.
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

    // Validated before the early returns: the SQL builder rejected a blank name only once a query ran, so the documented
    // IllegalArgumentException depended on the contents of ids.
    @Test
    public void testBatchGet_BlankSelectPropName_RejectedEvenForEmptyIds() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), java.util.Arrays.asList("name", " "), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), java.util.Arrays.asList("name", null), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), List.of(""), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet((Collection<Long>) null, List.of(" ")));
        // null or empty selectPropNames still select all properties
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
        verify(dao, Mockito.times(3)).list(ArgumentMatchers.eq(List.of("id")), condCaptor.capture());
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
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), ArgumentMatchers.any(Condition.class));
    }

    // Duplicates that straddle a chunk boundary must not produce the same entity twice.
    @Test
    public void testBatchGet_DuplicateIdsAcrossChunks_QueriedOnceAndReturnedOnce() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        stubListByChunkIds(dao);

        final List<IdAnnotatedEntity> result = dao.batchGet(List.of(1L, 2L, 1L), null, 2);

        assertEquals(List.of(1L, 2L), idsOf(result));
        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), condCaptor.capture());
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

    // Like most hand-written composite id classes, this one does not override equals/hashCode.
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

    // Equal composite ids given as beans without equals() were only de-duplicated by identity, so duplicates straddling a
    // chunk boundary returned (and counted) the same row twice, contradicting "duplicate ids are treated as one".
    @Test
    public void testBatchGetAndCount_CompositeBeanIdsWithoutEquals_DeduplicatedByIdValues() throws SQLException {
        final CompositeIdCrudDao dao = Mockito.mock(CompositeIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CompositeIdEntity.class).when(dao).targetEntityClass();
        // One row per OR-branch of the chunk condition, whose parameters are the (tenantId, rowId) pairs.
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
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        // A Set holding such ids (distinct by identity only) is de-duplicated by id values too.
        assertEquals(2, dao.batchGet(new LinkedHashSet<>(ids), null, 2).size());
        verify(dao, Mockito.times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List<CompositeId> manyIds = new ArrayList<>();
        for (long i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new CompositeId(i, i));
        }
        manyIds.add(new CompositeId(0L, 0L)); // equal to the first id, but would fall into a second chunk

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    public record CompositeIdRecord(Long tenantId, Long rowId) {
    }

    // The de-duplication and the incomplete-id filter of batchGet/count(ids) share a per-class cache of the id property
    // metadata (the filter used to resolve it per id): ids of alternating bean/record classes must still be keyed and
    // filtered with the properties of their own class.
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

        // (1, 2), (5, 6) and (8, 9): equal ids of the two classes are one, incomplete ones of either class are dropped.
        assertEquals(3, dao.batchGet(ids, null, 10).size());
        assertEquals(List.of(List.of(1L, 2L, 5L, 6L, 8L, 9L)), queriedParams);
        assertEquals(3, dao.count(ids));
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

    // A composite id with a binary (e.g. BINARY(16) UUID) component, whose equals/hashCode compare that component by content.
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
            return obj instanceof final BinaryKeyId other && java.util.Objects.equals(tenantId, other.tenantId) && Arrays.equals(uid, other.uid);
        }

        @Override
        public int hashCode() {
            return 31 * java.util.Objects.hashCode(tenantId) + Arrays.hashCode(uid);
        }
    }

    // BUG FIX: de-duplicating bean ids by their id property values compared a byte[] component by reference, so two equal
    // binary ids (equal by the id class's own equals, and de-duplicated before the by-value change) stayed apart: a
    // duplicate straddling a chunk boundary returned the same row twice and was counted twice.
    @Test
    public void testBatchGetAndCount_CompositeBeanIdsWithArrayComponent_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        // One row per OR-branch of the chunk condition, whose parameters are the (tenantId, uid) pairs.
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<BinaryKeyEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new BinaryKeyEntity((Long) params.get(i), (byte[]) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        // Separate but equal byte[] instances.
        final List<BinaryKeyId> ids = List.of(new BinaryKeyId(1L, new byte[] { 1, 2 }), new BinaryKeyId(3L, new byte[] { 3 }),
                new BinaryKeyId(1L, new byte[] { 1, 2 }));

        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List<BinaryKeyId> manyIds = new ArrayList<>();
        for (long i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new BinaryKeyId(i, new byte[] { (byte) i }));
        }
        manyIds.add(new BinaryKeyId(0L, new byte[] { 0 })); // equal to the first id, but would fall into a second chunk

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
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

    // BUG FIX: a Set of single array ids (e.g. byte[] binary UUIDs collected from the rows of a join column) was copied as
    // is, but a Set keeps content-equal arrays apart: a duplicate straddling a chunk boundary returned the same row twice
    // and was counted twice, while the same ids in a List were de-duplicated by content.
    @Test
    public void testBatchGetAndCount_SetOfBinaryIds_DeduplicatedByContent() throws SQLException {
        final BinaryIdCrudDao dao = Mockito.mock(BinaryIdCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryIdEntity.class).when(dao).targetEntityClass();
        // One row per id in the chunk's IN list.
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
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final Set<byte[]> manyIds = new LinkedHashSet<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            manyIds.add(new byte[] { (byte) i, (byte) (i >> 8) });
        }
        manyIds.add(new byte[] { 0, 0 }); // equal to the first id, but would fall into a second chunk

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(manyIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    // BUG FIX: Map ids were de-duplicated by Map.equals, which compares an array value (a byte[] id component) by
    // reference, so a duplicate straddling a chunk boundary returned the same row twice.
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGet_CompositeMapIdsWithArrayValue_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        // One row per OR-branch of the chunk condition (two parameters each).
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
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // count(Collection) shares distinctIds with batchGet but chunks by JdbcUtil.DEFAULT_BATCH_SIZE: a Map id whose byte[]
    // value is content-equal to an earlier id (and would land in a second chunk) must be dropped, so each id is counted once
    // by a single count(Condition) call. Before the content-based key, Map.equals compared the arrays by reference.
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testCount_CompositeMapIdsWithArrayValue_DeduplicatedByContent() throws SQLException {
        final BinaryKeyCrudDao dao = Mockito.mock(BinaryKeyCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BinaryKeyEntity.class).when(dao).targetEntityClass();
        // One row per OR-branch of the chunk condition (two parameters each).
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        final List mapIds = new ArrayList<>();
        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            mapIds.add(Map.of("tenantId", (long) i, "uid", new byte[] { (byte) i, (byte) (i >> 8) }));
        }
        mapIds.add(Map.of("tenantId", 0L, "uid", new byte[] { 0, 0 })); // equal to the first id, but would fall into a second chunk

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE, dao.count(mapIds));
        verify(dao, Mockito.times(1)).count(ArgumentMatchers.any(Condition.class));
    }

    // Guard (passes before and after the bean-id de-duplication): EntityId composite ids keep being de-duplicated by their
    // own (deep) equals(), Map composite ids by their content, and neither is read as a bean.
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

        verify(dao, Mockito.times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // BUG FIX: batchGet/count rejected a Map or bean id following an EntityId with a ClassCastException, while an EntityId
    // following a Map or bean id was an IllegalArgumentException; the exception type depended on the order of 'ids'.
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

    // An entity whose single id is null matches no row. It used to abort the whole batch with a NullPointerException
    // ("element cannot be mapped to a null key") from the id grouping instead of just being left unrefreshed.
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

        // Only null ids: nothing can match, so nothing is queried.
        assertEquals(0, dao.batchRefresh(List.of(unsaved)));
        assertEquals("new", unsaved.getName());
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // With no entities, the property names are still validated against the DAO's entity class: a null, blank or unknown name
    // used to be accepted when entities was empty and rejected otherwise.
    @Test
    public void testBatchRefresh_EmptyEntities_StillValidatesPropNames() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();

        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 10));
        assertEquals(0, dao.batchRefresh(List.of(), List.of("NAME"), 10)); // resolvable spelling, as for non-empty entities
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("noSuchProp"), 10));
        // A blank or null name is reported with a full message naming the parameter, not with the bare check label.
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [ ]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of(" "), 10)).getMessage());
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [name, null]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(new IdAnnotatedEntity(1L)), List.of("noSuchProp"), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("name"), 0));

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        // A DAO that reports no entity class has no class to resolve the names against: only a null/blank name is rejected,
        // with the same message.
        Mockito.doReturn(null).when(dao).targetEntityClass();
        assertEquals(0, dao.batchRefresh(List.of(), List.of("anything"), 10));
        assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: [name, ]",
                assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("name", ""), 10)).getMessage());
    }

    // Duplicate rows for one id are detected before any entity is refreshed: the exception used to be thrown in the middle of
    // the merge, after the entities of earlier rows had already been modified.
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

        // 3 rows for 3 ids (id 3 has none, id 2 has two): batchGet's own row-count check does not fire.
        Mockito.doReturn(List.of(row1, row2, row2Again)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(e1, e2, e3), List.of("name"), 10));
        assertEquals("stale1", e1.getName());
        assertEquals("stale2", e2.getName());
        assertEquals("stale3", e3.getName());
    }

    // Duplicate rows are checked per query batch: one row that the queries of two batches both return (a case-insensitive
    // collation matching the ids "abc" and "ABC" to the same row) is no duplicate. Checked across all batches, it was
    // reported as one although the table holds it once.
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

        // batchSize 1: ids 1 and 2 are queried by separate batches, and both queries return the row of id 1.
        Mockito.doReturn(List.of(row1)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(2, dao.batchRefresh(List.of(e1, e1Too, e2), List.of("name"), 1)); // the entities of id 1, each counted once
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh1", e1Too.getName());
        assertEquals("stale2", e2.getName()); // no row has id 2
        verify(dao, Mockito.times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // Two rows for one id in a later batch are still a duplicate, detected before the entities of the earlier batch are refreshed.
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

        // batchSize 2: batch [1, 2] returns the row of id 1; batch [3, 4] returns two rows of id 3 (no more rows than ids,
        // so batchGet's own row-count check does not fire).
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
    public void testCount_SumsAcrossChunksAndDeduplicates() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final List<Long> ids = new ArrayList<>();
        for (long i = 0; i <= JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            ids.add(i);
        }
        ids.add(0L); // duplicate: must not create a third chunk or be counted twice

        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size()).when(dao).count(ArgumentMatchers.any(Condition.class));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE + 1, dao.count(ids));

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, Mockito.times(2)).count(condCaptor.capture());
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
        verify(changingId, Mockito.times(2)).get("tenantId");
        verify(changingId, Mockito.times(2)).get("rowId");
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
        verify(incomplete, Mockito.times(2)).get("tenantId");
        verify(incomplete, Mockito.times(2)).get("rowId");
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

        // 2 matchable ids separated by an incomplete id and a null id with batchSize=2 must issue 1 full batch of 2, not 2 batches.
        final List ids = Arrays.asList(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 9L), null, Map.of("tenantId", 3L, "rowId", 4L));
        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        // Returning 2 rows when only 1 composite id in the chunk was matchable must still raise DuplicateResultException.
        Mockito.doReturn(List.of(new CompositeIdEntity(1L, 2L), new CompositeIdEntity(1L, 2L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        final List oneMatchableOneIncomplete = Arrays.asList(Map.of("tenantId", 1L, "rowId", 2L), Map.of("tenantId", 9L));
        assertThrows(DuplicateResultException.class, () -> dao.batchGet(oneMatchableOneIncomplete, null, 2));
    }

    @lombok.Data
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

    @Test
    @Tag("integration")
    void upsertsRejectMatchPropertiesExcludedFromTheLoadedRow() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:excluded_match_" + System.nanoTime());
        try (Connection connection = ds.getConnection()) {
            // Even a physical column cannot serve as a match key if the DAO omits it from every loaded row.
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
        Mockito.doReturn(row).when(dao).getOrNull(ArgumentMatchers.eq(1L), ArgumentMatchers.<Collection<String>> any());
        Mockito.doReturn(List.of(row)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertTrue(dao.refresh(target, names));
        assertEquals(1, dao.batchRefresh(List.of(target), names, 10));

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(ArgumentMatchers.eq(1L), selected.capture());
        verify(dao).list(selected.capture(), ArgumentMatchers.any(Condition.class));
        for (final Collection<String> projection : selected.getAllValues()) {
            assertEquals(List.of("name", "id"), List.copyOf(projection));
        }
    }

    // refresh/batchRefresh resolve a property-name spelling the bean info accepts to the canonical name (selected and merged
    // as such), and reject an unknown or blank one before querying.
    @SuppressWarnings("unchecked")
    @Test
    public void testRefreshAndBatchRefresh_ResolveNameSpellingAndRejectUnknownOrBlank() throws SQLException {
        final IdAnnotatedCrudDao dao = newDao();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity(1L);
        entity.setName("stale");
        final IdAnnotatedEntity row = new IdAnnotatedEntity(1L);
        row.setName("fresh");

        Mockito.doReturn(row).when(dao).getOrNull(ArgumentMatchers.eq(1L), ArgumentMatchers.<Collection<String>> any());
        assertTrue(dao.refresh(entity, List.of("NAME")));
        assertEquals("fresh", entity.getName());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(ArgumentMatchers.eq(1L), selected.capture());
        assertTrue(selected.getValue().contains("name"), String.valueOf(selected.getValue()));
        assertFalse(selected.getValue().contains("NAME"), String.valueOf(selected.getValue()));

        entity.setName("stale");
        Mockito.doReturn(List.of(row)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        assertEquals(1, dao.batchRefresh(List.of(entity), List.of("NAME"), 10));
        assertEquals("fresh", entity.getName());

        for (final List<String> bad : List.of(List.of("noSuchProp"), List.of(" "))) {
            final IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class, () -> dao.refresh(entity, bad));
            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(entity), bad, 10));
            // The blank name is reported with a full message naming the parameter, not with the bare check label.
            if (bad.get(0).isBlank()) {
                assertEquals("'propNamesToRefresh' cannot contain a null, empty or blank property name: " + bad, e1.getMessage());
            } else {
                assertTrue(e1.getMessage().startsWith("Property 'noSuchProp' is not a valid property of "), e1.getMessage());
            }
            assertEquals(e1.getMessage(), e2.getMessage());
        }

        verify(dao, Mockito.times(1)).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // An entity whose composite id holds null for a declared id property matches no row: batchRefresh leaves it unrefreshed and
    // does not query it, while the complete ids of the batch are refreshed.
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
        assertEquals(null, incomplete.getRowId());

        final ArgumentCaptor<Condition> cond = ArgumentCaptor.forClass(Condition.class);
        verify(dao).list(ArgumentMatchers.<Collection<String>> any(), cond.capture());
        assertEquals(List.of(1L, 2L), idParams(cond.getValue()));

        // Only incomplete ids: nothing is queried.
        assertEquals(0, dao.batchRefresh(List.of(incomplete), List.of("rowId"), 10));
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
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

    // refresh of an entity subclass uses the DAO's entity class: it selects the DAO entity's properties only, and a property
    // declared only by the subclass is not a property to refresh (the runtime class used to be used).
    @SuppressWarnings("unchecked")
    @Test
    public void testRefresh_EntitySubclass_UsesTheDaoEntityClass() throws SQLException {
        final BaseEntityDao dao = Mockito.mock(BaseEntityDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(BaseEntity.class).when(dao).targetEntityClass();
        final BaseEntity row = new BaseEntity();
        row.setId(3L);
        row.setName("fresh");
        Mockito.doReturn(row).when(dao).getOrNull(ArgumentMatchers.eq(3L), ArgumentMatchers.<Collection<String>> any());

        final SubEntity entity = new SubEntity();
        entity.setId(3L);
        entity.setName("stale");
        entity.setExtra("kept");

        assertTrue(dao.refresh(entity));
        assertEquals("fresh", entity.getName());
        assertEquals("kept", entity.getExtra());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).getOrNull(ArgumentMatchers.eq(3L), selected.capture());
        assertFalse(selected.getValue().contains("extra"), String.valueOf(selected.getValue()));

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> dao.refresh(entity, List.of("extra")));
        assertTrue(e.getMessage().contains("extra"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(entity), List.of("extra"), 10));
    }
}
