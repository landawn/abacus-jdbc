package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

/**
 * Regression tests for the default methods of {@link UncheckedCrudReadOps}, mirroring {@link CrudReadOpsTest}
 * so the unchecked twin keeps the same {@code get}/{@code notExists}/{@code batchGet}/{@code count(ids)} semantics.
 */
public class UncheckedCrudReadOpsTest extends TestBase {

    interface IdAnnotatedUncheckedCrudDao extends UncheckedCrudDao<IdAnnotatedEntity, Long, IdAnnotatedUncheckedCrudDao> {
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

    private static IdAnnotatedUncheckedCrudDao newDao() {
        final IdAnnotatedUncheckedCrudDao dao = Mockito.mock(IdAnnotatedUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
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

    private static void stubListByChunkIds(final IdAnnotatedUncheckedCrudDao dao) {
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
    public void testGet_EmptyWhenGetOrNullReturnsNull() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        when(dao.getOrNull(1L)).thenReturn(null);

        final Optional<IdAnnotatedEntity> result = dao.get(1L);

        assertFalse(result.isPresent());
        verify(dao).getOrNull(1L);
    }

    @Test
    public void testGet_WithSelectPropNames_DelegatesToGetOrNullWithSameProps() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final IdAnnotatedEntity entity = new IdAnnotatedEntity(2L);
        final List<String> props = List.of("id", "name");
        when(dao.getOrNull(2L, props)).thenReturn(entity);

        assertSame(entity, dao.get(2L, props).orElseNull());
        assertFalse(dao.get(3L, props).isPresent());
        verify(dao).getOrNull(2L, props);
        verify(dao).getOrNull(3L, props);
    }

    @Test
    public void testNotExists_NegatesExistsById() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        when(dao.exists(7L)).thenReturn(true, false);

        assertFalse(dao.notExists(7L));
        assertTrue(dao.notExists(7L));
    }

    @Test
    public void testBatchGet_EmptyIds_ReturnsEmptyWithoutQuerying() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();

        assertEquals(List.of(), dao.batchGet(List.of(), null, 10));
        assertEquals(List.of(), dao.batchGet((Collection<Long>) null, null, 10));
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testBatchGet_NonPositiveBatchSize_Rejected() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(), null, 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(1L), -1));
    }

    @Test
    public void testBatchGet_ChunksIdsByBatchSizeAndPreservesChunkOrder() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        stubListByChunkIds(dao);
        final List<Long> ids = List.of(1L, 2L, 3L, 4L, 5L);

        assertEquals(ids, idsOf(dao.batchGet(ids, List.of("id"), 2)));

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, Mockito.times(3)).list(ArgumentMatchers.eq(List.of("id")), condCaptor.capture());
        final List<Condition> chunks = condCaptor.getAllValues();
        assertEquals(List.of(1L, 2L), idParams(chunks.get(0)));
        assertEquals(List.of(3L, 4L), idParams(chunks.get(1)));
        assertEquals(List.of(5L), idParams(chunks.get(2)));
    }

    @Test
    public void testBatchGet_DuplicateIdsAcrossChunks_QueriedOnceAndReturnedOnce() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        stubListByChunkIds(dao);

        assertEquals(List.of(1L, 2L), idsOf(dao.batchGet(List.of(1L, 2L, 1L), 2)));

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> isNull(), condCaptor.capture());
        assertEquals(List.of(1L, 2L), idParams(condCaptor.getValue()));
    }

    @Test
    public void testBatchGet_ChunkReturningMoreRowsThanItsIds_ThrowsDuplicateResult() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        Mockito.doReturn(List.of(new IdAnnotatedEntity(1L), new IdAnnotatedEntity(1L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchGet(List.of(1L), null, 5));
        assertThrows(DuplicateResultException.class, () -> dao.batchGet(List.of(1L)));
    }

    // Mirrors CrudReadOpsTest: a null single id leaves that entity unrefreshed instead of failing the batch with an NPE.
    @Test
    public void testBatchRefresh_NullSingleIdEntity_LeftUnrefreshedInsteadOfNpe() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final IdAnnotatedEntity saved = new IdAnnotatedEntity(1L);
        saved.setName("stale");
        final IdAnnotatedEntity unsaved = new IdAnnotatedEntity(null);
        unsaved.setName("new");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity(1L);
        dbEntity.setName("fresh");
        Mockito.doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(saved, unsaved), List.of("name")));
        assertEquals("fresh", saved.getName());
        assertEquals("new", unsaved.getName());
        assertEquals(0, dao.batchRefresh(List.of(unsaved), 5));
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testCount_SumsAcrossChunksAndDeduplicates() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final List<Long> ids = new ArrayList<>();
        for (long i = 0; i <= JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
            ids.add(i);
        }
        ids.add(0L); // duplicate: must not create a third chunk or be counted twice

        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size()).when(dao).count(ArgumentMatchers.any(Condition.class));

        assertEquals(JdbcUtil.DEFAULT_BATCH_SIZE + 1, dao.count(ids));
        verify(dao, Mockito.times(2)).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testCount_EmptyIds_ReturnsZeroWithoutQuerying() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();

        assertEquals(0, dao.count(List.of()));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    @Test
    void batchGet_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("batch get failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertWrapsSqlException(failure, () -> dao.batchGet(List.of(1L), List.of("id"), 10));
    }

    @Test
    void count_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("count failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).count(ArgumentMatchers.any(Condition.class));

        assertWrapsSqlException(failure, () -> dao.count(List.of(1L)));
    }

    @Test
    void refresh_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("refresh failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());

        assertWrapsSqlException(failure, () -> dao.refresh(new IdAnnotatedEntity(1L)));
    }

    @Test
    void refreshWithProperties_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("selected refresh failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());

        assertWrapsSqlException(failure, () -> dao.refresh(new IdAnnotatedEntity(1L), List.of("name")));
    }

    @Test
    void batchRefresh_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("batch refresh failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertWrapsSqlException(failure, () -> dao.batchRefresh(List.of(new IdAnnotatedEntity(1L)), 10));
    }

    @Test
    void batchRefreshWithProperties_sqlException_wrapsUncheckedException() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
        final java.sql.SQLException failure = new java.sql.SQLException("selected batch refresh failed");
        Mockito.doAnswer(throwSql(failure)).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        assertWrapsSqlException(failure, () -> dao.batchRefresh(List.of(new IdAnnotatedEntity(1L)), List.of("name"), 10));
    }

    private static <T> org.mockito.stubbing.Answer<T> throwSql(final java.sql.SQLException failure) {
        return invocation -> {
            throw failure;
        };
    }

    private static void assertWrapsSqlException(final java.sql.SQLException failure, final org.junit.jupiter.api.function.Executable action) {
        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, action);
        assertSame(failure, thrown.getCause());
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGetAndCount_SingleId_RejectsNonScalarEvenAfterNullOrValidScalar() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();

        for (final Object badId : List.of(java.util.Map.of("id", 1L), com.landawn.abacus.util.EntityId.of("id", 1L), new IdAnnotatedEntity(1L))) {
            final List afterNull = java.util.Arrays.asList(null, badId);
            final List afterScalar = java.util.Arrays.asList(1L, badId);

            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(afterNull, null, 5));
            assertThrows(IllegalArgumentException.class, () -> dao.batchGet(afterScalar, null, 5));
            assertThrows(IllegalArgumentException.class, () -> dao.count(afterNull));
            assertThrows(IllegalArgumentException.class, () -> dao.count(afterScalar));
        }

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).count(ArgumentMatchers.any(Condition.class));
    }

    // Unchecked twin of CrudReadOpsTest.testBatchRefresh_EmptyEntities_StillValidatesPropNames.
    @Test
    public void testBatchRefresh_EmptyEntities_StillValidatesPropNames() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();

        assertEquals(0, dao.batchRefresh(List.of(), List.of("name"), 10));
        assertEquals(0, dao.batchRefresh(List.of(), List.of("NAME"), 10)); // resolvable spelling, as for non-empty entities
        assertEquals(0, dao.batchRefresh(List.of(), List.of("name")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("noSuchProp"), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("noSuchProp")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of(" "), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), java.util.Arrays.asList("name", null), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(new IdAnnotatedEntity(1L)), List.of("noSuchProp"), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), List.of("name"), 0));

        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
    }

    // Unchecked twin of CrudReadOpsTest.testBatchRefresh_DuplicateRows_ThrowsBeforeModifyingAnyEntity.
    @Test
    public void testBatchRefresh_DuplicateRows_ThrowsBeforeModifyingAnyEntity() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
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
        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(e1, e2, e3), 10));
        assertEquals("stale1", e1.getName());
        assertEquals("stale2", e2.getName());
        assertEquals("stale3", e3.getName());
    }

    // Unchecked twin of CrudReadOpsTest.testBatchRefresh_SameRowReturnedByTwoBatches_IsNotADuplicate.
    @Test
    public void testBatchRefresh_SameRowReturnedByTwoBatches_IsNotADuplicate() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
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

    // Unchecked twin of CrudReadOpsTest.testBatchRefresh_DuplicateRowsInALaterBatch_ThrowsBeforeModifyingAnyEntity.
    @Test
    public void testBatchRefresh_DuplicateRowsInALaterBatch_ThrowsBeforeModifyingAnyEntity() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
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

    // Unchecked twin of CrudReadOpsTest.testRefreshAndBatchRefresh_ResolveNameSpellingAndRejectUnknownOrBlank.
    @SuppressWarnings("unchecked")
    @Test
    public void testRefreshAndBatchRefresh_ResolveNameSpellingAndRejectUnknownOrBlank() {
        final IdAnnotatedUncheckedCrudDao dao = newDao();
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

        final ArgumentCaptor<Collection<String>> batchSelected = ArgumentCaptor.forClass(Collection.class);
        verify(dao).list(batchSelected.capture(), ArgumentMatchers.any(Condition.class));
        assertTrue(batchSelected.getValue().contains("name"), String.valueOf(batchSelected.getValue()));
        assertFalse(batchSelected.getValue().contains("NAME"), String.valueOf(batchSelected.getValue()));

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

    interface CompositeIdUncheckedCrudDao
            extends UncheckedCrudDao<CrudReadOpsTest.CompositeIdEntity, CrudReadOpsTest.CompositeId, CompositeIdUncheckedCrudDao> {
    }

    // Unchecked twin of CrudReadOpsTest.testBatchGet_CompositeIds_DropsIncompleteIdsBeforeChunkingAndDuplicateCheck.
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testBatchGet_CompositeIds_DropsIncompleteIdsBeforeChunkingAndDuplicateCheck() {
        final CompositeIdUncheckedCrudDao dao = Mockito.mock(CompositeIdUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(CrudReadOpsTest.CompositeIdEntity.class).when(dao).targetEntityClass();
        Mockito.doAnswer(inv -> {
            final List<Object> params = idParams((Condition) inv.getArgument(1));
            final List<CrudReadOpsTest.CompositeIdEntity> result = new ArrayList<>();
            for (int i = 0; i < params.size(); i += 2) {
                result.add(new CrudReadOpsTest.CompositeIdEntity((Long) params.get(i), (Long) params.get(i + 1)));
            }
            return result;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> idParams((Condition) inv.getArgument(0)).size() / 2).when(dao).count(ArgumentMatchers.any(Condition.class));

        // 2 matchable ids separated by incomplete ids and a null id with batchSize=2 must issue 1 full batch of 2, not 2 batches.
        final List ids = java.util.Arrays.asList(java.util.Map.of("tenantId", 1L, "rowId", 2L), java.util.Map.of("tenantId", 9L), null,
                java.util.Map.of("tenantId", 3L, "rowId", 4L));
        assertEquals(2, dao.batchGet(ids, null, 2).size());
        verify(dao, Mockito.times(1)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        assertEquals(2, dao.count(ids));

        // Bean ids: one holding null for a declared id property is dropped too.
        final List beanIds = List.of(new CrudReadOpsTest.CompositeId(1L, 2L), new CrudReadOpsTest.CompositeId(5L, null),
                new CrudReadOpsTest.CompositeId(3L, 4L));
        assertEquals(2, dao.batchGet(beanIds, null, 2).size());
        verify(dao, Mockito.times(2)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        // Returning 2 rows when only 1 composite id in the chunk was matchable must still raise DuplicateResultException.
        Mockito.doReturn(List.of(new CrudReadOpsTest.CompositeIdEntity(1L, 2L), new CrudReadOpsTest.CompositeIdEntity(1L, 2L)))
                .when(dao)
                .list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        final List oneMatchableOneIncomplete = java.util.Arrays.asList(java.util.Map.of("tenantId", 1L, "rowId", 2L), java.util.Map.of("tenantId", 9L));
        assertThrows(DuplicateResultException.class, () -> dao.batchGet(oneMatchableOneIncomplete, null, 2));
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(final Throwable failure) throws E {
        throw (E) failure;
    }

    interface UncheckedRecordCompositeCrudDao
            extends UncheckedCrudDao<CrudReadOpsTest.RecordCompEntity, CrudReadOpsTest.CompKeyRecord, UncheckedRecordCompositeCrudDao> {
        @Override
        default List<CrudReadOpsTest.RecordCompEntity> batchGet(final Collection<? extends CrudReadOpsTest.CompKeyRecord> ids,
                final Collection<String> selectPropNames, final int batchSize) {
            for (final CrudReadOpsTest.CompKeyRecord key : ids) {
                assertNotNull(key);
            }
            throw new AssertionError("batchRefresh must query via list(selectPropNames, condition) rather than batchGet");
        }
    }

    @Test
    public void testCount_WithBatchSize() {
        final IdAnnotatedUncheckedCrudDao unchecked = mock(IdAnnotatedUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(IdAnnotatedEntity.class).when(unchecked).targetEntityClass();
        doAnswer(inv -> ((Condition) inv.getArgument(0)).parameters().size()).when(unchecked).count(any(Condition.class));

        // Non-positive batchSize rejected even when ids is null or empty
        assertThrows(IllegalArgumentException.class, () -> unchecked.count(List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> unchecked.count(null, -1));

        assertEquals(0, unchecked.count(null, 2));
        verify(unchecked, never()).count(any(Condition.class));

        // Deduplicates and chunks by batchSize
        final List<Long> ids = List.of(1L, 2L, 3L, 2L, 4L, 5L);
        assertEquals(5, unchecked.count(ids, 2));
        verify(unchecked, times(3)).count(any(Condition.class));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testCompositeRefreshAndCountOverflowAndSqlTranslation() {
        // Composite-ID batchRefresh on UncheckedCrudDao (no heap pollution / no batchGet call).
        final UncheckedRecordCompositeCrudDao uncheckedCompDao = mock(UncheckedRecordCompositeCrudDao.class, CALLS_REAL_METHODS);
        doReturn(CrudReadOpsTest.RecordCompEntity.class).when(uncheckedCompDao).targetEntityClass();

        final CrudReadOpsTest.RecordCompEntity db1 = new CrudReadOpsTest.RecordCompEntity(1L, 10L, "fresh1");
        final CrudReadOpsTest.RecordCompEntity db2 = new CrudReadOpsTest.RecordCompEntity(1L, 20L, "fresh2");
        doReturn(List.of(db1, db2)).when(uncheckedCompDao).list(anyCollection(), any(Condition.class));

        final CrudReadOpsTest.RecordCompEntity e1 = new CrudReadOpsTest.RecordCompEntity(1L, 10L, "stale1");
        final CrudReadOpsTest.RecordCompEntity e2 = new CrudReadOpsTest.RecordCompEntity(1L, 20L, "stale2");
        assertEquals(2, uncheckedCompDao.batchRefresh(List.of(e1, e2), List.of("name"), 10));
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh2", e2.getName());
        verify(uncheckedCompDao, times(1)).list(anyCollection(), any(Condition.class));

        // Composite-ID refresh(entity, propNames) selects ONLY requested props.
        doReturn(Optional.of(new CrudReadOpsTest.RecordCompEntity(null, null, "unchecked-new"))).when(uncheckedCompDao)
                .findOnlyOne(anyCollection(), any(Condition.class));
        final CrudReadOpsTest.RecordCompEntity uncheckedTarget = new CrudReadOpsTest.RecordCompEntity(2L, 20L, "old");
        assertTrue(uncheckedCompDao.refresh(uncheckedTarget, List.of("NAME")));
        assertEquals("unchecked-new", uncheckedTarget.getName());
        assertEquals(2L, uncheckedTarget.getTenantId());
        assertEquals(20L, uncheckedTarget.getItemId());
        final ArgumentCaptor<Collection<String>> uncheckedCompProps = ArgumentCaptor.forClass(Collection.class);
        verify(uncheckedCompDao).findOnlyOne(uncheckedCompProps.capture(), any(Condition.class));
        assertEquals(List.of("name"), List.copyOf(uncheckedCompProps.getValue()));

        // UncheckedCrudReadOps.count(ids, batchSize) ArithmeticException overflow and SQLException -> UncheckedSQLException.
        final IdAnnotatedUncheckedCrudDao overflowDao = mock(IdAnnotatedUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(IdAnnotatedEntity.class).when(overflowDao).targetEntityClass();
        final AtomicInteger callIdx = new AtomicInteger();
        doAnswer(inv -> callIdx.getAndIncrement() == 0 ? Integer.MAX_VALUE : 1).when(overflowDao).count(any(Condition.class));
        assertThrows(ArithmeticException.class, () -> overflowDao.count(List.of(1L, 2L), 1));

        final IdAnnotatedUncheckedCrudDao sqlFailDao = mock(IdAnnotatedUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(IdAnnotatedEntity.class).when(sqlFailDao).targetEntityClass();
        final SQLException sqlEx = new SQLException("count-boom");
        doAnswer(inv -> sneakyThrow(sqlEx)).when(sqlFailDao).count(any(Condition.class));
        final UncheckedSQLException wrapped = assertThrows(UncheckedSQLException.class, () -> sqlFailDao.count(List.of(1L), 1));
        assertSame(sqlEx, wrapped.getCause());
    }
}
