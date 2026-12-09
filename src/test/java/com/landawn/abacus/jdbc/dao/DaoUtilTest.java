package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.IsNull;
import com.landawn.abacus.query.condition.Or;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Result;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.function.Function;

public class DaoUtilTest extends TestBase {

    @Test
    public void testPublicDaoInspectionRejectsNullArguments() {
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isCacheable(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isCrudReadOps(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isCrudJoinEntityReadOps(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityReadOps(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isUncheckedReadOps(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isDaoOperationDeclaringClass(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isCrudDaoOperationDeclaringClass(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityHelperDeclaringClass(null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.generateId(null));
        assertEquals(null, DaoUtil.getDeclaredIdExtractor(null));
    }

    @Test
    public void testUncheckedSql_TranslatesSqlAcquisitionCauseButRetainsConnectionStateFailure() {
        final SQLException sqlFailure = new SQLException("connection unavailable");
        final CannotGetJdbcConnectionException springSqlFailure = new CannotGetJdbcConnectionException("connection unavailable", sqlFailure);
        final UncheckedSQLException translated = assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedSql(() -> {
            throw springSqlFailure;
        }));
        assertSame(sqlFailure, translated.getCause());

        final CannotGetJdbcConnectionException stateFailure = new CannotGetJdbcConnectionException("no connection",
                new IllegalStateException("null connection"));
        assertSame(stateFailure, assertThrows(CannotGetJdbcConnectionException.class, () -> DaoUtil.uncheckedSql(() -> {
            throw stateFailure;
        })));
    }

    // BUG FIX: uncheckedSql shared the futures conversion, which no longer restores the interrupt status (a future's
    // InterruptedException was raised on another thread), so an InterruptedException thrown on the calling thread by an
    // Unchecked prepare* action (sneaky, or wrapped by a DAO proxy) lost the thread's interrupt status.
    @Test
    public void testUncheckedSql_RestoresInterruptStatusForInterruptedExceptionOnCallingThread() {
        final InterruptedException direct = new InterruptedException("direct");
        final java.lang.reflect.UndeclaredThrowableException wrapped = new java.lang.reflect.UndeclaredThrowableException(new InterruptedException("proxy"));

        for (final Exception failure : List.of(direct, wrapped)) {
            try {
                final com.landawn.abacus.exception.UncheckedInterruptedException thrown = assertThrows(
                        com.landawn.abacus.exception.UncheckedInterruptedException.class, () -> DaoUtil.uncheckedSql(() -> {
                            throw DaoUtilTest.<RuntimeException> sneakyThrow(failure);
                        }));

                assertTrue(thrown.getCause() instanceof InterruptedException, String.valueOf(failure));
                assertTrue(Thread.currentThread().isInterrupted(), "interrupt status lost for " + failure);
            } finally {
                Thread.interrupted();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    interface TestCrudJoinDao extends CrudDao<Object, Long, TestCrudJoinDao>, CrudJoinEntityHelper<Object, Long, TestCrudJoinDao> {
    }

    interface TestUncheckedCrudJoinDao
            extends UncheckedCrudDao<Object, Long, TestUncheckedCrudJoinDao>, UncheckedCrudJoinEntityHelper<Object, Long, TestUncheckedCrudJoinDao> {
    }

    interface TestJoinHelperOnly extends JoinEntityHelper<Object, TestDao> {
    }

    interface TestUncheckedJoinHelperOnly extends UncheckedJoinEntityHelper<Object, TestUncheckedDao> {
    }

    interface TestDao extends Dao<Object, TestDao> {
    }

    interface TestUncheckedDao extends UncheckedDao<Object, TestUncheckedDao> {
    }

    @Test
    public void testConfigureForLargeResult_UsesTrackedSettersAndPreservesStreamingFetchSize() throws SQLException {
        final int[] fetchDirection = new int[1];
        final int[] fetchSize = new int[1];
        final PreparedStatement stmt = DaoTest.fetchTrackingStatement(fetchDirection, fetchSize);
        final java.sql.Connection conn = Mockito.mock(java.sql.Connection.class);
        Mockito.when(conn.prepareStatement(Mockito.anyString())).thenReturn(stmt);

        try (com.landawn.abacus.jdbc.PreparedQuery pq = JdbcUtil.prepareQuery(conn, "SELECT 1")) {
            assertSame(pq, DaoUtil.configureForLargeResult(pq));
            verify(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        }
        assertEquals(17, fetchSize[0]);

        fetchSize[0] = Integer.MIN_VALUE;
        Mockito.clearInvocations(stmt);
        try (com.landawn.abacus.jdbc.PreparedQuery pq = JdbcUtil.prepareQuery(conn, "SELECT 1")) {
            DaoUtil.configureForLargeResult(pq);
            verify(stmt, Mockito.never()).setFetchSize(Mockito.anyInt());
        }
    }

    @Test
    public void testGetCrudDao() {
        TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class);

        assertSame(dao, DaoUtil.getCrudReadOps(dao));
    }

    @Test
    public void testGetUncheckedCrudDao() {
        TestUncheckedCrudJoinDao dao = Mockito.mock(TestUncheckedCrudJoinDao.class);

        assertSame(dao, DaoUtil.getCrudReadOps(dao));
    }

    @Test
    public void testGetDao_RejectsJoinHelperWithoutDao() {
        TestJoinHelperOnly helper = Mockito.mock(TestJoinHelperOnly.class);

        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(helper));
    }

    @Test
    public void testGetUncheckedDao_RejectsJoinHelperWithoutDao() {
        TestUncheckedJoinHelperOnly helper = Mockito.mock(TestUncheckedJoinHelperOnly.class);

        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(helper));
    }

    @Test
    public void testIsSelectQuery() {
        assertTrue(SqlParser.isSelectQuery("  select * from demo"));
        assertFalse(SqlParser.isSelectQuery("update demo set name = 'x'"));
    }

    @Test
    public void testIsInsertQuery() {
        assertTrue(SqlParser.isInsertQuery("insert into demo(id) values (1)"));
        assertFalse(SqlParser.isInsertQuery("delete from demo"));
    }

    // CTE and leading-comment SQL classification exercises the keyword scanner.
    @Test
    public void testIsSelectQuery_WithLeadingCommentsAndCte() {
        final String sql = "  -- leading comment\n/* block comment */\n# shell comment\nWITH cte AS (SELECT 'not final' AS name) SELECT * FROM cte";

        assertTrue(SqlParser.isSelectQuery(sql));
    }

    @Test
    public void testIsInsertQuery_WithRecursiveCte() {
        final String sql = "WITH RECURSIVE cte AS (SELECT 1) INSERT INTO audit_log(id) SELECT id FROM cte";

        assertTrue(SqlParser.isInsertQuery(sql));
    }

    // isReadOnlyQuery / isReadOrInsertQuery are the public gates used by the DaoImpl proxy to enforce
    // ReadOnlyDao (SELECT-only) and NonUpdateDao (SELECT/INSERT-only) restrictions.
    @Test
    public void testIsReadOnlyQuery() {
        assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM demo"));
        assertTrue(SqlParser.isReadOnlyQuery("  select id from demo where name = 'DELETE'")); // 'DELETE' is a literal, not a keyword
        assertFalse(SqlParser.isReadOnlyQuery("INSERT INTO demo(id) VALUES (1)"));
        assertFalse(SqlParser.isReadOnlyQuery("UPDATE demo SET name = 'x'"));
        assertFalse(SqlParser.isReadOnlyQuery("DELETE FROM demo"));
        assertFalse(SqlParser.isReadOnlyQuery("MERGE INTO demo USING src ON (demo.id = src.id) WHEN MATCHED THEN UPDATE SET name = src.name"));
        assertFalse(SqlParser.isReadOnlyQuery("SELECT * INTO demo_copy FROM demo"));
        assertFalse(SqlParser.isReadOnlyQuery("WITH c AS (DELETE FROM demo RETURNING *) SELECT * FROM c")); // mutating CTE
        assertFalse(SqlParser.isReadOnlyQuery(null));
    }

    @Test
    public void testisReadOrInsertQuery() {
        assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM demo"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO demo(id) VALUES (1)"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO demo(id) VALUES (1) ON CONFLICT DO NOTHING")); // never overwrites
        assertFalse(SqlParser.isReadOrInsertQuery("UPDATE demo SET name = 'x'"));
        assertFalse(SqlParser.isReadOrInsertQuery("DELETE FROM demo"));
        assertFalse(SqlParser.isReadOrInsertQuery("MERGE INTO demo USING src ON (demo.id = src.id) WHEN MATCHED THEN UPDATE SET name = src.name"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT OR REPLACE INTO demo(id) VALUES (1)"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO demo(id) VALUES (1) ON DUPLICATE KEY UPDATE name = 'x'"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO demo(id) VALUES (1) ON CONFLICT(id) DO UPDATE SET name = 'x'"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT OVERWRITE TABLE demo SELECT * FROM staging"));
        assertFalse(SqlParser.isReadOrInsertQuery("SELECT * INTO demo_copy FROM demo"));
        assertFalse(SqlParser.isReadOrInsertQuery(null));
    }

    @Test
    public void testIsSelectQuery_CommentsOnly() {
        assertFalse(SqlParser.isSelectQuery(" /* block */ -- line\n # shell\n "));
    }

    // Simple entity for extractId / createIdExtractor tests
    public static final class SimpleEntity {
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    public static final class CompositeKeyEntity {
        private long orderId;
        private int lineNum;

        public long getOrderId() {
            return orderId;
        }

        public void setOrderId(long orderId) {
            this.orderId = orderId;
        }

        public int getLineNum() {
            return lineNum;
        }

        public void setLineNum(int lineNum) {
            this.lineNum = lineNum;
        }
    }

    @Test
    public void testExtractId_SingleId() {
        BeanInfo beanInfo = ParserUtil.getBeanInfo(SimpleEntity.class);
        SimpleEntity entity = new SimpleEntity();
        entity.setId(42L);

        Long id = DaoUtil.extractId(entity, List.of("id"), beanInfo);
        assertEquals(42L, id);
    }

    @Test
    public void testExtractId_CompositeId() {
        BeanInfo beanInfo = ParserUtil.getBeanInfo(CompositeKeyEntity.class);
        CompositeKeyEntity entity = new CompositeKeyEntity();
        entity.setOrderId(10L);
        entity.setLineNum(2);

        Seid id = DaoUtil.extractId(entity, Arrays.asList("orderId", "lineNum"), beanInfo);
        assertNotNull(id);
        assertEquals(10L, (Long) id.get("orderId"));
        assertEquals(2, (Integer) id.get("lineNum"));
    }

    @Test
    public void testCreateIdExtractor_SingleId() {
        BeanInfo beanInfo = ParserUtil.getBeanInfo(SimpleEntity.class);
        Function<SimpleEntity, Long> extractor = DaoUtil.createIdExtractor(List.of("id"), beanInfo);

        SimpleEntity entity = new SimpleEntity();
        entity.setId(99L);

        assertEquals(99L, extractor.apply(entity));
    }

    @Test
    public void testCreateIdExtractor_CompositeId() {
        BeanInfo beanInfo = ParserUtil.getBeanInfo(CompositeKeyEntity.class);
        Function<CompositeKeyEntity, Seid> extractor = DaoUtil.createIdExtractor(Arrays.asList("orderId", "lineNum"), beanInfo);

        CompositeKeyEntity entity = new CompositeKeyEntity();
        entity.setOrderId(5L);
        entity.setLineNum(3);

        Seid id = extractor.apply(entity);
        assertNotNull(id);
        assertEquals(5L, (Long) id.get("orderId"));
    }

    @Test
    public void testIdExtractionRejectsEmptyIdPropertyList() {
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(SimpleEntity.class);
        final SimpleEntity entity = new SimpleEntity();

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.extractId(entity, List.of(), beanInfo));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.createIdExtractor(List.of(), beanInfo));
    }

    @Test
    public void testGetRefreshSelectPropNames_ContainsAllIds() {
        Collection<String> propsToRefresh = Arrays.asList("id", "name");
        Collection<String> result = DaoUtil.getRefreshSelectPropNames(propsToRefresh, List.of("id"));
        assertSame(propsToRefresh, result);
    }

    @Test
    public void testGetRefreshSelectPropNames_MissingId() {
        Collection<String> propsToRefresh = Arrays.asList("name");
        Collection<String> result = DaoUtil.getRefreshSelectPropNames(propsToRefresh, List.of("id"));
        assertTrue(result.contains("id"));
        assertTrue(result.contains("name"));
    }

    @Test
    public void testSinglePropValuesToCondition_PreservesSqlNullSemantics() {
        assertTrue(DaoUtil.singlePropValuesToCondition("name", List.of("Alice"), null) instanceof In);
        assertTrue(DaoUtil.singlePropValuesToCondition("name", Arrays.asList((Object) null), null) instanceof IsNull);

        final List<String> mixedValues = Arrays.asList("Alice", null);
        assertTrue(DaoUtil.singlePropValuesToCondition("name", mixedValues, null) instanceof Or);
        assertEquals(Arrays.asList("Alice", null), mixedValues, "building the predicate must not mutate the caller's collection");

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.singlePropValuesToCondition("", List.of("Alice"), null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.singlePropValuesToCondition("name", List.of(), null));
    }

    // Filters.idToCond(EntityId) rendered one equality per key the id CONTAINS, so an EntityId lacking a declared id property
    // matched every row agreeing on the present ones. Every declared id property is rendered now; an id lacking one, or
    // holding null for one, matches no row (not IS NULL), and keys beyond the declared properties are ignored.
    @SuppressWarnings("deprecation")
    @Test
    public void testIdsToCondition_EntityIdRendersEveryDeclaredIdProperty() {
        final List<String> idPropNames = List.of("tenantId", "rowId");
        final EntityId complete = EntityId.of("tenantId", 1L, "rowId", 2L);
        final EntityId lackingRowId = EntityId.of("tenantId", 1L);
        final EntityId nullRowId = EntityId.of("tenantId", 1L, "rowId", null);
        final EntityId extraKey = EntityId.of("tenantId", 3L, "rowId", 4L, "name", "ignored");

        final Condition cond = DaoUtil.idsToCondition(List.of(complete, lackingRowId, nullRowId, extraKey), idPropNames, true, false, null);
        assertTrue(cond instanceof Or);
        final List<Condition> branches = ((Or) cond).conditions();
        assertEquals(2, branches.size(), "the ids that can match a row, one AND branch each");
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        // Only ids that can match no row: null (the callers skip the batch without a query), nothing is rendered as IS NULL.
        assertNull(DaoUtil.idsToCondition(List.of(lackingRowId, nullRowId), idPropNames, true, false, null));

        // The documented rejections are kept: an empty batch, a null element, an EntityId with no keys, no declared id property.
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(), idPropNames, true, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(Arrays.asList(complete, null), idPropNames, true, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(Seid.of("Row")), idPropNames, true, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(complete), List.of(), true, false, null));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testEntityIdToCondition_LackingOrNullComponentMatchesNoRow() {
        final List<String> idPropNames = List.of("tenantId", "rowId");

        final Condition cond = DaoUtil.entityIdToCondition(EntityId.of("tenantId", 1L, "rowId", 2L, "name", "ignored"), idPropNames, null);
        assertEquals(idPropNames, equalPropNames(cond));
        assertEquals(List.of(1L, 2L), cond.parameters());

        assertNull(DaoUtil.entityIdToCondition(EntityId.of("tenantId", 1L), idPropNames, null));
        assertNull(DaoUtil.entityIdToCondition(EntityId.of("rowId", 2L), idPropNames, null));
        assertNull(DaoUtil.entityIdToCondition(EntityId.of("tenantId", 1L, "rowId", null), idPropNames, null));
        assertNull(DaoUtil.entityIdToCondition(EntityId.of("tenantId", null, "rowId", 2L), idPropNames, null));

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.entityIdToCondition(null, idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.entityIdToCondition(Seid.of("Row"), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.entityIdToCondition(EntityId.of("tenantId", 1L), null, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.entityIdToCondition(EntityId.of("tenantId", 1L), List.of(), null));
    }

    public static class RowKey {
        private Long tenantId;
        private Long rowId;

        public RowKey() {
        }

        public RowKey(final Long tenantId, final Long rowId) {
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

    public record RowKeyRecord(Long tenantId, Long rowId, String name) {
    }

    public static class TenantOnlyKey {
        private Long tenantId;

        public TenantOnlyKey() {
        }

        public TenantOnlyKey(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }
    }

    private static Map<String, Object> mapId(final Object... keyValues) {
        final Map<String, Object> map = new HashMap<>();

        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }

        return map;
    }

    // Filters.anyOfAllEqual matched a Map id on the keys it CONTAINS and rendered a null id property of a Map or bean id as
    // IS NULL (matching every row holding NULL in a nullable key column), while getOrNull/exists bind NULL and match
    // nothing. Map and bean/record ids follow the EntityId rule now: every declared id property is rendered, an id lacking
    // one or holding null for one matches no row, and keys/properties beyond the declared ones are ignored.
    @Test
    public void testIdsToCondition_MapAndBeanIdsRenderEveryDeclaredIdProperty() {
        final List<String> idPropNames = List.of("tenantId", "rowId");

        final Map<String, Object> completeMap = mapId("tenantId", 1L, "rowId", 2L);
        final Map<String, Object> lackingRowIdMap = mapId("tenantId", 1L);
        final Map<String, Object> nullRowIdMap = mapId("tenantId", 1L, "rowId", null);
        final Map<String, Object> extraKeyMap = mapId("tenantId", 3L, "rowId", 4L, "name", "ignored");

        final Condition mapCond = DaoUtil.idsToCondition(Arrays.asList(completeMap, null, lackingRowIdMap, nullRowIdMap, extraKeyMap), idPropNames, false, true,
                null);
        assertTrue(mapCond instanceof Or);
        List<Condition> branches = ((Or) mapCond).conditions();
        assertEquals(2, branches.size(), "the ids that can match a row, one AND branch each; the null id is skipped");
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        assertNull(DaoUtil.idsToCondition(List.of(lackingRowIdMap, nullRowIdMap), idPropNames, false, true, null));

        final RowKey completeKey = new RowKey(1L, 2L);
        final RowKey nullRowIdKey = new RowKey(1L, null);
        final RowKeyRecord nullTenantIdRecord = new RowKeyRecord(null, 2L, "ignored");
        final RowKeyRecord extraPropRecord = new RowKeyRecord(3L, 4L, "ignored");

        final Condition beanCond = DaoUtil.idsToCondition(Arrays.asList(completeKey, null, nullRowIdKey, nullTenantIdRecord, extraPropRecord), idPropNames,
                false, false, null);
        assertTrue(beanCond instanceof Or);
        branches = ((Or) beanCond).conditions();
        assertEquals(2, branches.size());
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        assertNull(DaoUtil.idsToCondition(List.of(nullRowIdKey, nullTenantIdRecord), idPropNames, false, false, null));

        // The documented rejections are kept: an empty batch, every element null, Maps and beans mixed, a bean lacking a
        // declared id property, a non-bean id, no declared id property.
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(), idPropNames, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(), idPropNames, false, true, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(), List.of("id"), false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(Arrays.asList(null, null), idPropNames, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(Arrays.asList(null, null), idPropNames, false, true, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(completeKey, completeMap), idPropNames, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(completeMap, completeKey), idPropNames, false, true, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(new TenantOnlyKey(1L)), idPropNames, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of("1-2"), idPropNames, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(completeKey), List.of(), false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(completeMap), List.of(), false, true, null));
    }

    @Test
    public void testIdsToCondition_NullIdPropNameListRejectedBeforeSingleIdShortcut() {
        // idPropNameList is validated before the single-id shortcut reads its size: an IAE, not an NPE.
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(1L, 2L), null, false, false, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(mapId("id", 1L)), null, false, true, null));
    }

    // The upsert match rejects a nested property path: Filters.allEqual read "inner.street" through the nested bean but rendered
    // it as a qualified column, so Dao.upsert(entity, List.of("inner.street")) failed in the database ("Column INNER.STREET not
    // found"). Direct properties are matched with their values bound with the property types.
    @Test
    public void testTypedAllEqual_RejectsNestedPropertyPath() throws SQLException {
        final NestedHolder holder = new NestedHolder();
        holder.setId(5L);
        holder.setInner(new NestedInner());
        holder.getInner().setStreet("Main");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.typedAllEqual(holder, List.of("id", "inner.street")));
        assertTrue(failure.getMessage().contains("inner.street"), failure.getMessage());

        final Condition cond = DaoUtil.typedAllEqual(holder, List.of("id"));
        assertEquals(List.of("id"), equalPropNames(cond));
        assertTrue(cond.parameters().get(0) instanceof DaoUtil.TypedParameter);
        assertEquals(5L, ((DaoUtil.TypedParameter) cond.parameters().get(0)).value());

        // The public entry point fails before any query is run.
        final NestedHolderDao dao = Mockito.mock(NestedHolderDao.class, Mockito.CALLS_REAL_METHODS);
        assertThrows(IllegalArgumentException.class, () -> dao.upsert(holder, List.of("inner.street")));
        Mockito.verify(dao, Mockito.never()).findOnlyOne(Mockito.any(Condition.class));
    }

    interface NestedHolderDao extends Dao<NestedHolder, NestedHolderDao> {
    }

    public static class NestedHolder {
        private Long id;
        private NestedInner inner;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public NestedInner getInner() {
            return inner;
        }

        public void setInner(final NestedInner inner) {
            this.inner = inner;
        }
    }

    public static class NestedInner {
        private String street;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    // Production path of a single composite Map/bean/record id (batchGet/count chunk of one id); the former standalone
    // compositeIdToCondition helper was unused by src/main and is gone.
    private static Condition singleCompositeIdCondition(final Object id, final List<String> idPropNames, final BeanInfo entityInfo) {
        final Condition cond = DaoUtil.idsToCondition(Arrays.asList(id), idPropNames, false, id instanceof Map, entityInfo);

        if (cond == null) {
            return null;
        }

        assertTrue(cond instanceof Or, String.valueOf(cond));
        assertEquals(1, ((Or) cond).conditions().size());
        return ((Or) cond).conditions().get(0);
    }

    @Test
    public void testIdsToCondition_SingleCompositeIdLackingOrNullComponentMatchesNoRow() {
        final List<String> idPropNames = List.of("tenantId", "rowId");

        Condition cond = singleCompositeIdCondition(mapId("tenantId", 1L, "rowId", 2L, "name", "ignored"), idPropNames, null);
        assertEquals(idPropNames, equalPropNames(cond));
        assertEquals(List.of(1L, 2L), cond.parameters());
        cond = singleCompositeIdCondition(new RowKey(3L, 4L), idPropNames, null);
        assertEquals(idPropNames, equalPropNames(cond));
        assertEquals(List.of(3L, 4L), cond.parameters());
        cond = singleCompositeIdCondition(new RowKeyRecord(5L, 6L, "ignored"), idPropNames, null);
        assertEquals(idPropNames, equalPropNames(cond));
        assertEquals(List.of(5L, 6L), cond.parameters());

        assertNull(singleCompositeIdCondition(mapId("tenantId", 1L), idPropNames, null));
        assertNull(singleCompositeIdCondition(mapId("rowId", 2L), idPropNames, null));
        assertNull(singleCompositeIdCondition(mapId("tenantId", 1L, "rowId", null), idPropNames, null));
        assertNull(singleCompositeIdCondition(mapId(), idPropNames, null));
        assertNull(singleCompositeIdCondition(new RowKey(1L, null), idPropNames, null));
        assertNull(singleCompositeIdCondition(new RowKey(null, 2L), idPropNames, null));
        assertNull(singleCompositeIdCondition(new RowKeyRecord(null, 2L, "ignored"), idPropNames, null));

        assertThrows(IllegalArgumentException.class, () -> singleCompositeIdCondition(null, idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> singleCompositeIdCondition("1-2", idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> singleCompositeIdCondition(new TenantOnlyKey(1L), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> singleCompositeIdCondition(new RowKey(1L, 2L), null, null));
        assertThrows(IllegalArgumentException.class, () -> singleCompositeIdCondition(new RowKey(1L, 2L), List.of(), null));
    }

    // checkCompositeIds validates every id BEFORE batchGet/count de-duplicate them. An invalid id (an empty EntityId, a bean
    // whose class lacks a declared id property, a Map among beans) could share its de-duplication key with a valid one and
    // was then dropped silently, so whether it was rejected depended on its position in 'ids'.
    @Test
    public void testCheckCompositeIds_RejectsInvalidIdsRegardlessOfOrder() {
        final List<String> idPropNames = List.of("tenantId", "rowId");
        final RowKey validKey = new RowKey(1L, 2L);
        final RowKeyRecord validRecord = new RowKeyRecord(3L, 4L, "ignored");
        final Map<String, Object> validMap = mapId("tenantId", 1L, "rowId", 2L);
        final EntityId validEntityId = EntityId.of("tenantId", 1L, "rowId", 2L);

        // (e) valid ids pass in any order; null Map/bean elements are skipped and an incomplete id (lacking a declared id
        // property or holding null for one) is not invalid: it matches no row.
        assertDoesNotThrow(() -> DaoUtil.checkCompositeIds(List.of(validKey, validRecord, validKey), idPropNames, false, false));
        assertDoesNotThrow(() -> DaoUtil.checkCompositeIds(Arrays.asList(null, validRecord, validKey, null), idPropNames, false, false));
        assertDoesNotThrow(() -> DaoUtil.checkCompositeIds(List.of(new RowKey(1L, null), new RowKeyRecord(null, 4L, "x")), idPropNames, false, false));
        assertDoesNotThrow(() -> DaoUtil.checkCompositeIds(Arrays.asList(null, validMap, mapId("tenantId", 1L), mapId()), idPropNames, false, true));
        assertDoesNotThrow(() -> DaoUtil.checkCompositeIds(List.of(validEntityId, EntityId.of("tenantId", 1L)), idPropNames, true, false));

        // (a) a bean whose class lacks a declared id property is rejected after a valid id of another class, as it is alone
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(new TenantOnlyKey(1L)), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validKey, new TenantOnlyKey(1L)), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.checkCompositeIds(Arrays.asList(validRecord, null, validKey, new TenantOnlyKey(1L)), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validKey, "1-2"), idPropNames, false, false));

        // (b) a Map after a valid bean, a bean after a valid Map
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validKey, validMap), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validRecord, validKey, validMap), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validMap, validKey), idPropNames, false, true));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(null, validMap, validRecord), idPropNames, false, true));

        // (c) an empty or null EntityId is rejected whatever its position
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validEntityId, Seid.of("Row")), idPropNames, true, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(Seid.of("Row"), validEntityId), idPropNames, true, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(validEntityId, null), idPropNames, true, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(null, validEntityId), idPropNames, true, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validEntityId, validKey), idPropNames, true, false));

        // (d) all-null Map/bean ids, no ids, no id property names
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(null, null), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(null, null), idPropNames, false, true));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(), idPropNames, false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(), idPropNames, true, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validKey), List.of(), false, false));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(validEntityId), null, true, false));
    }

    // BUG FIX: a Map or bean among EntityIds was rejected with a ClassCastException (the cast to EntityId), while an EntityId
    // among Maps/beans was an IllegalArgumentException, so the exception type depended on which element came first. Both
    // helpers now reject every mixed batch with an IllegalArgumentException, and the element of 'ids' is named 'id'.
    @Test
    public void testCheckCompositeIdsAndIdsToCondition_EntityIdMixedWithMapOrBean_IllegalArgumentInEitherOrder() {
        final List<String> idPropNames = List.of("tenantId", "rowId");
        final EntityId entityId = EntityId.of("tenantId", 1L, "rowId", 2L);
        final RowKey bean = new RowKey(3L, 4L);
        final RowKeyRecord record = new RowKeyRecord(5L, 6L, "ignored");
        final Map<String, Object> map = mapId("tenantId", 7L, "rowId", 8L);

        // EntityId first (isEntityId): used to be a ClassCastException.
        for (final Object other : List.of(bean, record, map)) {
            final boolean isMap = other instanceof Map;

            assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(entityId, other), idPropNames, true, false));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(Arrays.asList(null, entityId, other), idPropNames, true, false));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(entityId, other), idPropNames, true, false, null));

            // Map/bean first: an IllegalArgumentException already, and still one.
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkCompositeIds(List.of(other, entityId), idPropNames, false, isMap));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.idsToCondition(List.of(other, entityId), idPropNames, false, isMap, null));
        }

        // The messages name the element of 'ids' ('id'), not a parameter 'entityId' that neither helper has.
        final IllegalArgumentException nullId = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.checkCompositeIds(Arrays.asList(entityId, null), idPropNames, true, false));
        assertTrue(nullId.getMessage().contains("'id'"), nullId.getMessage());
        assertFalse(nullId.getMessage().contains("entityId"), nullId.getMessage());

        final IllegalArgumentException emptyId = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.checkCompositeIds(List.of(entityId, Seid.of("Row")), idPropNames, true, false));
        assertTrue(emptyId.getMessage().contains("'ids'"), emptyId.getMessage());
        assertFalse(emptyId.getMessage().contains("'entityId'"), emptyId.getMessage());

        final IllegalArgumentException mixed = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.checkCompositeIds(List.of(entityId, bean), idPropNames, true, false));
        assertTrue(mixed.getMessage().contains("EntityId"), mixed.getMessage());
        assertTrue(mixed.getMessage().contains(RowKey.class.getName()), mixed.getMessage());
    }

    private static List<String> equalPropNames(final Condition and) {
        assertTrue(and instanceof And, String.valueOf(and));
        final List<String> propNames = new java.util.ArrayList<>();

        for (final Condition c : ((And) and).conditions()) {
            assertTrue(c instanceof Equal, String.valueOf(c));
            propNames.add(((Equal) c).propName());
        }

        return propNames;
    }

    @Test
    public void testAddSuppressedIfDifferent_GuardsAgainstSelfSuppression() {
        final RuntimeException primary = new RuntimeException("primary");
        final RuntimeException secondary = new RuntimeException("secondary");

        DaoUtil.addSuppressedIfDifferent(primary, secondary);
        DaoUtil.addSuppressedIfDifferent(primary, primary);

        assertEquals(1, primary.getSuppressed().length);
        assertSame(secondary, primary.getSuppressed()[0]);
    }

    @Test
    public void testUncheckedComplete_Success() {
        List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.completed(null));
        // an already-completed future drains cleanly without raising
        assertDoesNotThrow(() -> DaoUtil.uncheckedComplete(futures));
    }

    @Test
    public void testUncheckedCompleteSum_Success() {
        List<ContinuableFuture<Integer>> futures = Arrays.asList(ContinuableFuture.completed(3), ContinuableFuture.completed(5));
        int sum = DaoUtil.uncheckedCompleteSum(futures);
        assertEquals(8, sum);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testUncheckedComplete_DrainsAllFuturesBeforeThrowing() {
        final ContinuableFuture<Void> failed = Mockito.mock(ContinuableFuture.class);
        final ContinuableFuture<Void> second = Mockito.mock(ContinuableFuture.class);
        final Result<Void, Exception> failedResult = ContinuableFuture.<Void> run(() -> {
            throw new SQLException("first");
        }).getAsResult();
        final Result<Void, Exception> secondResult = ContinuableFuture.completed((Void) null).getAsResult();
        Mockito.when(failed.getAsResult()).thenReturn(failedResult);
        Mockito.when(second.getAsResult()).thenReturn(secondResult);

        assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(Arrays.asList(failed, second)));

        verify(second).getAsResult();
    }

    @Test
    public void testUncheckedCompleteSum_ThrowsOnOverflow() {
        final List<ContinuableFuture<Integer>> futures = Arrays.asList(ContinuableFuture.completed(Integer.MAX_VALUE), ContinuableFuture.completed(1));

        assertThrows(ArithmeticException.class, () -> DaoUtil.uncheckedCompleteSum(futures));
    }

    @Test
    public void testComplete_Success() throws SQLException {
        List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.completed(null));
        // an already-completed future drains cleanly without raising
        assertDoesNotThrow(() -> DaoUtil.complete(futures));
    }

    @Test
    public void testCompleteSum_Success() throws SQLException {
        List<ContinuableFuture<Integer>> futures = Arrays.asList(ContinuableFuture.completed(2), ContinuableFuture.completed(4));
        int sum = DaoUtil.completeSum(futures);
        assertEquals(6, sum);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testComplete_DrainsAllFuturesBeforeThrowing() {
        final ContinuableFuture<Void> failed = Mockito.mock(ContinuableFuture.class);
        final ContinuableFuture<Void> second = Mockito.mock(ContinuableFuture.class);
        final Result<Void, Exception> failedResult = ContinuableFuture.<Void> run(() -> {
            throw new SQLException("first");
        }).getAsResult();
        final Result<Void, Exception> secondResult = ContinuableFuture.completed((Void) null).getAsResult();
        Mockito.when(failed.getAsResult()).thenReturn(failedResult);
        Mockito.when(second.getAsResult()).thenReturn(secondResult);

        assertThrows(SQLException.class, () -> DaoUtil.complete(Arrays.asList(failed, second)));

        verify(second).getAsResult();
    }

    @Test
    public void testCompletionMethodsPreserveLaterFailuresAsSuppressed() {
        final SQLException firstComplete = new SQLException("first");
        final SQLException secondComplete = new SQLException("second");
        SQLException thrown = assertThrows(SQLException.class, () -> DaoUtil.complete(Arrays.asList(ContinuableFuture.run(() -> {
            throw firstComplete;
        }), ContinuableFuture.run(() -> {
            throw secondComplete;
        }))));
        assertSame(firstComplete, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(secondComplete, thrown.getSuppressed()[0]);

        final SQLException firstSum = new SQLException("first sum");
        final SQLException secondSum = new SQLException("second sum");
        thrown = assertThrows(SQLException.class, () -> DaoUtil.completeSum(Arrays.asList(ContinuableFuture.call(() -> {
            throw firstSum;
        }), ContinuableFuture.call(() -> {
            throw secondSum;
        }))));
        assertSame(firstSum, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(secondSum, thrown.getSuppressed()[0]);

        final SQLException firstUnchecked = new SQLException("first unchecked");
        final SQLException secondUnchecked = new SQLException("second unchecked");
        UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                () -> DaoUtil.uncheckedComplete(Arrays.asList(ContinuableFuture.run(() -> {
                    throw firstUnchecked;
                }), ContinuableFuture.run(() -> {
                    throw secondUnchecked;
                }))));
        assertSame(firstUnchecked, uncheckedThrown.getCause());
        assertEquals(1, firstUnchecked.getSuppressed().length);
        assertSame(secondUnchecked, firstUnchecked.getSuppressed()[0]);

        final SQLException firstUncheckedSum = new SQLException("first unchecked sum");
        final SQLException secondUncheckedSum = new SQLException("second unchecked sum");
        uncheckedThrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedCompleteSum(Arrays.asList(ContinuableFuture.call(() -> {
            throw firstUncheckedSum;
        }), ContinuableFuture.call(() -> {
            throw secondUncheckedSum;
        }))));
        assertSame(firstUncheckedSum, uncheckedThrown.getCause());
        assertEquals(1, firstUncheckedSum.getSuppressed().length);
        assertSame(secondUncheckedSum, firstUncheckedSum.getSuppressed()[0]);
    }

    @Test
    public void testCompletionMethodsPreserveSuppressedFailuresWhenUnwrappingSqlCause() {
        final SQLException firstChecked = new SQLException("first checked");
        final SQLException secondChecked = new SQLException("second checked");
        final RuntimeException checkedWrapper = new RuntimeException(firstChecked);

        final SQLException checkedThrown = assertThrows(SQLException.class, () -> DaoUtil.complete(Arrays.asList(ContinuableFuture.run(() -> {
            throw checkedWrapper;
        }), ContinuableFuture.run(() -> {
            throw secondChecked;
        }))));

        assertSame(firstChecked, checkedThrown);
        assertEquals(1, checkedThrown.getSuppressed().length);
        assertSame(secondChecked, checkedThrown.getSuppressed()[0]);

        final SQLException firstUnchecked = new SQLException("first unchecked");
        final SQLException secondUnchecked = new SQLException("second unchecked");
        final RuntimeException uncheckedWrapper = new RuntimeException(firstUnchecked);

        final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                () -> DaoUtil.uncheckedComplete(Arrays.asList(ContinuableFuture.run(() -> {
                    throw uncheckedWrapper;
                }), ContinuableFuture.run(() -> {
                    throw secondUnchecked;
                }))));

        assertSame(firstUnchecked, uncheckedThrown.getCause());
        assertEquals(1, firstUnchecked.getSuppressed().length);
        assertSame(secondUnchecked, firstUnchecked.getSuppressed()[0]);
    }

    @Test
    public void testUncheckedCompletionRethrowsExistingUncheckedSQLException() {
        final UncheckedSQLException expected = new UncheckedSQLException(new SQLException("failure"));
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(List.of(ContinuableFuture.run(() -> {
            throw expected;
        }))));

        assertSame(expected, thrown);
    }

    @Test
    public void testCompletionKeepsFirstRuntimeFailureWhenLaterFutureFailsWithSqlException() {
        for (final boolean unchecked : new boolean[] { false, true }) {
            final IllegalArgumentException first = new IllegalArgumentException("first task");
            final SQLException later = new SQLException("later task");
            final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw later;
            }, Runnable::run));

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                if (unchecked) {
                    DaoUtil.uncheckedComplete(futures);
                } else {
                    DaoUtil.complete(futures);
                }
            });
            assertSame(first, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertSame(later, thrown.getSuppressed()[0]);

            final IllegalArgumentException firstSum = new IllegalArgumentException("first sum task");
            final SQLException laterSum = new SQLException("later sum task");
            final List<ContinuableFuture<Integer>> counts = List.of(ContinuableFuture.call(() -> {
                throw firstSum;
            }, Runnable::run), ContinuableFuture.call(() -> {
                throw laterSum;
            }, Runnable::run));

            final IllegalArgumentException sumThrown = assertThrows(IllegalArgumentException.class, () -> {
                if (unchecked) {
                    DaoUtil.uncheckedCompleteSum(counts);
                } else {
                    DaoUtil.completeSum(counts);
                }
            });
            assertSame(firstSum, sumThrown);
            assertEquals(1, sumThrown.getSuppressed().length);
            assertSame(laterSum, sumThrown.getSuppressed()[0]);
        }
    }

    // BUG FIX: the later failures are collected as suppressed exceptions on the first failure, which the conversion
    // unwraps when it is a wrapper: for a task that threw an InvocationTargetException or UndeclaredThrowableException
    // around an Error or a runtime exception, they were lost. (A plain runtime exception, an UncheckedSQLException and an
    // Error keep them, as before: getAsResult() reports the first two unwrapped, and the Error branch moved them already.)
    @Test
    public void testCompletionMethodsKeepLaterFailuresWhenTheFirstTaskFailureIsUnwrapped() {
        for (int firstKind = 0; firstKind < 4; firstKind++) {
            for (int variant = 0; variant < 4; variant++) {
                final int v = variant;
                final LinkageError error = new LinkageError("first task");
                final IllegalStateException wrappedRuntime = new IllegalStateException("first task, wrapped");
                final SQLException sqlCause = new SQLException("first task");
                final Exception first = switch (firstKind) {
                    case 0 -> new java.lang.reflect.InvocationTargetException(error);
                    case 1 -> new java.lang.reflect.UndeclaredThrowableException(wrappedRuntime);
                    case 2 -> new IllegalStateException("first task");
                    default -> new UncheckedSQLException(sqlCause);
                };
                final boolean checkedVariant = v == 0 || v == 2;
                final Throwable expected = switch (firstKind) {
                    case 0 -> error;
                    case 1 -> wrappedRuntime;
                    case 2 -> first;
                    // The checked completion methods report the SQLException an UncheckedSQLException carries, as they did.
                    default -> checkedVariant ? sqlCause : first;
                };
                final SQLException later = new SQLException("later task");
                final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.call(() -> {
                    throw first;
                }, Runnable::run), ContinuableFuture.run(() -> {
                    throw later;
                }, Runnable::run));
                final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                    throw first;
                }, Runnable::run), ContinuableFuture.call(() -> {
                    throw later;
                }, Runnable::run));

                final Throwable thrown = assertThrows(Throwable.class, () -> {
                    switch (v) {
                        case 0 -> DaoUtil.complete(runs);
                        case 1 -> DaoUtil.uncheckedComplete(runs);
                        case 2 -> DaoUtil.completeSum(calls);
                        default -> DaoUtil.uncheckedCompleteSum(calls);
                    }
                });

                final String context = "first kind " + firstKind + ", variant " + v;
                assertSame(expected, thrown, context);
                assertTrue(Arrays.asList(thrown.getSuppressed()).contains(later), context);
            }
        }
    }

    // BUG FIX: getAsResult() reports a task that itself failed with an InterruptedException unwrapped, and the conversion
    // of the collected failure interrupted the calling thread for it, although nothing had interrupted that thread (a
    // later blocking call of the caller then failed at once). Only an interrupt of the waiting thread is restored.
    @Test
    public void testCompletionMethodsDoNotInterruptCallerForTaskInterruptedException() {
        for (int variant = 0; variant < 4; variant++) {
            final int v = variant;
            final InterruptedException taskFailure = new InterruptedException("task");
            final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                throw taskFailure;
            }, Runnable::run));
            final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                throw taskFailure;
            }, Runnable::run));

            try {
                final com.landawn.abacus.exception.UncheckedInterruptedException thrown = assertThrows(
                        com.landawn.abacus.exception.UncheckedInterruptedException.class, () -> {
                            switch (v) {
                                case 0 -> DaoUtil.complete(runs);
                                case 1 -> DaoUtil.uncheckedComplete(runs);
                                case 2 -> DaoUtil.completeSum(calls);
                                default -> DaoUtil.uncheckedCompleteSum(calls);
                            }
                        });

                assertSame(taskFailure, thrown.getCause(), "variant " + v);
                assertFalse(Thread.currentThread().isInterrupted(), "variant " + v + " interrupted the calling thread");
            } finally {
                Thread.interrupted();
            }
        }
    }

    // BUG FIX: getAsResult() reports a task that threw an Error as the ExecutionException carrying it, which the completion
    // methods turned into an UncheckedException wrapping the Error (and the later failures, collected on the carrier, were
    // dropped). The parallel join loads/deletes now propagate the Error itself, as their sequential overloads do.
    @Test
    public void testCompletionMethodsPropagateTaskErrorWithLaterFailuresSuppressed() {
        for (int variant = 0; variant < 4; variant++) {
            final int v = variant;
            final LinkageError first = new LinkageError("first task");
            final SQLException later = new SQLException("later task");
            final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw later;
            }, Runnable::run));
            final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.call(() -> {
                throw later;
            }, Runnable::run));

            final LinkageError thrown = assertThrows(LinkageError.class, () -> {
                switch (v) {
                    case 0 -> DaoUtil.complete(runs);
                    case 1 -> DaoUtil.uncheckedComplete(runs);
                    case 2 -> DaoUtil.completeSum(calls);
                    default -> DaoUtil.uncheckedCompleteSum(calls);
                }
            });

            assertSame(first, thrown, "variant " + v);
            assertEquals(1, thrown.getSuppressed().length, "variant " + v);
            assertSame(later, thrown.getSuppressed()[0], "variant " + v);
        }
    }

    private static Throwable taskFailureOf(final Throwable collected) {
        return collected instanceof java.util.concurrent.ExecutionException && collected.getCause() != null ? collected.getCause() : collected;
    }

    private static <T> java.util.concurrent.Callable<T> failingWith(final Throwable failure) {
        return () -> {
            if (failure instanceof final Error error) {
                throw error;
            }

            throw (Exception) failure;
        };
    }

    // BUG FIX: an Error a LATER task threw is the failure thrown as well. Collected after an ordinary failure of an earlier
    // future, it ended up as a suppressed ExecutionException under that failure (an SQLException callers catch and retry), so
    // "an Error thrown by a task is rethrown as itself" held only when its future was the first to fail. The failures
    // collected before it are kept, in order, and the first Error stays primary over a later one.
    @Test
    public void testCompletionMethodsPropagateLaterTaskErrorWithEarlierFailuresSuppressed() {
        for (int variant = 0; variant < 4; variant++) {
            final int v = variant;
            final SQLException first = new SQLException("first task");
            final IllegalStateException second = new IllegalStateException("second task");
            final LinkageError error = new LinkageError("third task");
            final SQLException fourth = new SQLException("fourth task");
            final AssertionError laterError = new AssertionError("fifth task");
            final List<Throwable> failures = List.of(first, second, error, fourth, laterError);
            final List<ContinuableFuture<Void>> runs = new java.util.ArrayList<>();
            final List<ContinuableFuture<Integer>> calls = new java.util.ArrayList<>();

            for (final Throwable failure : failures) {
                runs.add(ContinuableFuture.run(() -> failingWith(failure).call(), Runnable::run));
                calls.add(ContinuableFuture.call(failingWith(failure), Runnable::run));
            }

            final LinkageError thrown = assertThrows(LinkageError.class, () -> {
                switch (v) {
                    case 0 -> DaoUtil.complete(runs);
                    case 1 -> DaoUtil.uncheckedComplete(runs);
                    case 2 -> DaoUtil.completeSum(calls);
                    default -> DaoUtil.uncheckedCompleteSum(calls);
                }
            });

            assertSame(error, thrown, "variant " + v);

            // The former primary first (still carrying the failure that was suppressed on it), then the later failures.
            final Throwable[] suppressed = thrown.getSuppressed();
            assertEquals(3, suppressed.length, "variant " + v + ": " + Arrays.toString(suppressed));
            assertSame(first, suppressed[0], "variant " + v);
            assertEquals(1, first.getSuppressed().length, "variant " + v);
            assertSame(second, first.getSuppressed()[0], "variant " + v);
            assertSame(fourth, suppressed[1], "variant " + v);
            assertSame(laterError, taskFailureOf(suppressed[2]), "variant " + v);
        }
    }

    // A single ordinary failure before the Error, and nothing after it: the reversed order of
    // testCompletionMethodsPropagateTaskErrorWithLaterFailuresSuppressed.
    @Test
    public void testCompletionMethodsPropagateTaskErrorCollectedAfterAnSqlFailure() {
        for (int variant = 0; variant < 4; variant++) {
            final int v = variant;
            final SQLException first = new SQLException("first task");
            final LinkageError later = new LinkageError("later task");
            final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw later;
            }, Runnable::run));
            final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.call(() -> {
                throw later;
            }, Runnable::run));

            final LinkageError thrown = assertThrows(LinkageError.class, () -> {
                switch (v) {
                    case 0 -> DaoUtil.complete(runs);
                    case 1 -> DaoUtil.uncheckedComplete(runs);
                    case 2 -> DaoUtil.completeSum(calls);
                    default -> DaoUtil.uncheckedCompleteSum(calls);
                }
            });

            assertSame(later, thrown, "variant " + v);
            assertEquals(1, thrown.getSuppressed().length, "variant " + v);
            assertSame(first, thrown.getSuppressed()[0], "variant " + v);
            assertEquals(0, first.getSuppressed().length, "variant " + v + ": the Error is not suppressed on the failure it replaces");
        }
    }

    // BUG FIX: a VirtualMachineError a later task threw stayed a suppressed ExecutionException under an ordinary Error an
    // earlier task threw (an AssertionError, which a caller may catch); it now takes its place, as in the library's other
    // cleanup paths, with the former primary (carrying the failures suppressed on it) suppressed on it. The first
    // VirtualMachineError stays primary over a later one.
    @Test
    public void testCompletionMethodsPropagateLaterVirtualMachineErrorOverEarlierOrdinaryError() {
        for (int variant = 0; variant < 4; variant++) {
            final int v = variant;
            final SQLException first = new SQLException("first task");
            final AssertionError error = new AssertionError("second task");
            final StackOverflowError vmError = new StackOverflowError("third task");
            final OutOfMemoryError laterVmError = new OutOfMemoryError("fourth task");
            final SQLException fifth = new SQLException("fifth task");
            final List<ContinuableFuture<Void>> runs = new java.util.ArrayList<>();
            final List<ContinuableFuture<Integer>> calls = new java.util.ArrayList<>();

            for (final Throwable failure : List.of(first, error, vmError, laterVmError, fifth)) {
                runs.add(ContinuableFuture.run(() -> failingWith(failure).call(), Runnable::run));
                calls.add(ContinuableFuture.call(failingWith(failure), Runnable::run));
            }

            final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> {
                switch (v) {
                    case 0 -> DaoUtil.complete(runs);
                    case 1 -> DaoUtil.uncheckedComplete(runs);
                    case 2 -> DaoUtil.completeSum(calls);
                    default -> DaoUtil.uncheckedCompleteSum(calls);
                }
            });

            assertSame(vmError, thrown, "variant " + v);

            final Throwable[] suppressed = thrown.getSuppressed();
            assertEquals(3, suppressed.length, "variant " + v + ": " + Arrays.toString(suppressed));
            // The former primary, still carrying the failure collected before it.
            assertSame(error, taskFailureOf(suppressed[0]), "variant " + v);
            assertTrue(Arrays.asList(suppressed[0].getSuppressed()).contains(first), "variant " + v);
            assertSame(laterVmError, taskFailureOf(suppressed[1]), "variant " + v);
            assertSame(fifth, suppressed[2], "variant " + v);
        }
    }

    // BUG FIX: inside a transaction the parallel join loads run their tasks on the calling thread; an InterruptedException such
    // a task failed with was converted as one from another thread, so the calling thread lost its interrupt request. With
    // ranOnCallingThread, complete/uncheckedComplete set the interrupt status when that exception is wrapped (the
    // UncheckedInterruptedException thrown) or suppressed on an earlier failure; for tasks on other threads they leave it alone.
    @Test
    public void testCompletionOfTasksRunOnTheCallingThreadRestoresTheInterruptStatus() {
        try {
            for (final boolean callingThread : new boolean[] { false, true }) {
                for (int variant = 0; variant < 2; variant++) {
                    final int v = variant;
                    final InterruptedException interrupted = new InterruptedException("task interrupted");
                    final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                        throw interrupted;
                    }, DaoUtil.CALLING_THREAD));

                    final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class, () -> {
                        if (v == 0) {
                            DaoUtil.complete(runs, callingThread);
                        } else {
                            DaoUtil.uncheckedComplete(runs, callingThread);
                        }
                    });

                    assertSame(interrupted, thrown.getCause());
                    assertEquals(callingThread, Thread.interrupted(), "variant " + v + ", calling thread " + callingThread);

                    // Suppressed on the failure of a task awaited before it.
                    final SQLException first = new SQLException("first task");
                    final InterruptedException laterInterrupted = new InterruptedException("second task interrupted");
                    final List<ContinuableFuture<Void>> twoRuns = List.of(ContinuableFuture.run(() -> {
                        throw first;
                    }, DaoUtil.CALLING_THREAD), ContinuableFuture.run(() -> {
                        throw laterInterrupted;
                    }, DaoUtil.CALLING_THREAD));

                    final Exception primary = assertThrows(Exception.class, () -> {
                        if (v == 0) {
                            DaoUtil.complete(twoRuns, callingThread);
                        } else {
                            DaoUtil.uncheckedComplete(twoRuns, callingThread);
                        }
                    });

                    assertSame(first, v == 0 ? primary : primary.getCause());
                    assertTrue(Arrays.asList(first.getSuppressed()).contains(laterInterrupted), Arrays.toString(first.getSuppressed()));
                    assertEquals(callingThread, Thread.interrupted(), "variant " + v + ", calling thread " + callingThread);
                }
            }
        } finally {
            Thread.interrupted();
        }
    }

    // The Error of a task is thrown also when the calling thread was interrupted while waiting for an earlier future: the
    // interruption, collected first, is kept as suppressed, and the interrupt status is restored.
    @Test
    public void testCompletionMethodsPropagateTaskErrorWhenCallerIsInterrupted() {
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();

        try {
            for (int variant = 0; variant < 4; variant++) {
                final int v = variant;
                final Thread caller = Thread.currentThread();
                final LinkageError error = new LinkageError("second task");

                // Set before the first task is submitted: it runs until the completion method, having collected the
                // interruption of its wait, clears the flag to keep waiting, so the wait is interrupted whatever the timing.
                caller.interrupt();

                try {
                    final com.landawn.abacus.util.Throwables.Runnable<Exception> untilTheWaitWasInterrupted = () -> {
                        while (caller.isInterrupted()) {
                            Thread.onSpinWait();
                        }
                    };
                    final List<ContinuableFuture<Void>> runs = v < 2
                            ? List.of(ContinuableFuture.run(untilTheWaitWasInterrupted, executor), ContinuableFuture.run(() -> {
                                throw error;
                            }, Runnable::run))
                            : null;
                    final List<ContinuableFuture<Integer>> calls = v < 2 ? null : List.of(ContinuableFuture.call(() -> {
                        untilTheWaitWasInterrupted.run();
                        return 1;
                    }, executor), ContinuableFuture.call(() -> {
                        throw error;
                    }, Runnable::run));

                    final LinkageError thrown = assertThrows(LinkageError.class, () -> {
                        switch (v) {
                            case 0 -> DaoUtil.complete(runs);
                            case 1 -> DaoUtil.uncheckedComplete(runs);
                            case 2 -> DaoUtil.completeSum(calls);
                            default -> DaoUtil.uncheckedCompleteSum(calls);
                        }
                    });

                    assertSame(error, thrown, "variant " + v);
                    assertEquals(1, thrown.getSuppressed().length, "variant " + v);
                    assertTrue(thrown.getSuppressed()[0] instanceof InterruptedException, "variant " + v + ": " + thrown.getSuppressed()[0]);
                    assertTrue(caller.isInterrupted(), "variant " + v + " must restore the interrupt status");
                } finally {
                    Thread.interrupted();
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // BUG FIX: an interrupt of the waiting thread made getAsResult() return at once for every remaining future, so the
    // completion methods threw while a parallel join task was still running and writing the caller's entities (or
    // deleting rows). They now wait for every task, then report the interruption and restore the interrupt status.
    @Test
    public void testCompletionMethodsAwaitRunningTasksWhenCallerIsInterrupted() {
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();

        try {
            for (int variant = 0; variant < 4; variant++) {
                final int v = variant;
                final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
                final List<ContinuableFuture<Void>> runs = v < 2 ? List.of(ContinuableFuture.run(() -> {
                    Thread.sleep(300);
                    finished.set(true);
                }, executor)) : null;
                final List<ContinuableFuture<Integer>> calls = v < 2 ? null : List.of(ContinuableFuture.call(() -> {
                    Thread.sleep(300);
                    finished.set(true);
                    return 1;
                }, executor));

                Thread.currentThread().interrupt();

                try {
                    assertThrows(com.landawn.abacus.exception.UncheckedInterruptedException.class, () -> {
                        switch (v) {
                            case 0 -> DaoUtil.complete(runs);
                            case 1 -> DaoUtil.uncheckedComplete(runs);
                            case 2 -> DaoUtil.completeSum(calls);
                            default -> DaoUtil.uncheckedCompleteSum(calls);
                        }
                    });
                    assertTrue(finished.get(), "variant " + v + " returned while its task was still running");
                    assertTrue(Thread.currentThread().isInterrupted(), "variant " + v + " must restore the interrupt status");
                } finally {
                    Thread.interrupted();
                }
            }

            // A task that itself failed with an InterruptedException while the caller is interrupted ends the wait.
            final InterruptedException taskFailure = new InterruptedException("task");
            final List<ContinuableFuture<Void>> failed = List.of(ContinuableFuture.run(() -> {
                throw taskFailure;
            }, Runnable::run));
            Thread.currentThread().interrupt();

            try {
                assertThrows(com.landawn.abacus.exception.UncheckedInterruptedException.class, () -> DaoUtil.complete(failed));
            } finally {
                Thread.interrupted();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // The interruption is collected as the failure of the future awaited when it happened, so the first failure in list
    // order stays primary, and the futures after the interrupted wait are still awaited.
    @Test
    public void testCompletionMethodsAfterInterruptedWait_KeepListOrderAndAwaitLaterTasks() {
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();

        try {
            for (final boolean unchecked : new boolean[] { false, true }) {
                // An earlier failure stays primary; the interruption while awaiting the later, running task is suppressed.
                final SQLException earlier = new SQLException("earlier task");
                final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
                final List<ContinuableFuture<Integer>> counts = List.of(ContinuableFuture.call(() -> {
                    throw earlier;
                }, Runnable::run), ContinuableFuture.call(() -> {
                    Thread.sleep(300);
                    finished.set(true);
                    return 1;
                }, executor));

                Thread.currentThread().interrupt();

                try {
                    final Throwable thrown = unchecked ? assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedCompleteSum(counts)).getCause()
                            : assertThrows(SQLException.class, () -> DaoUtil.completeSum(counts));
                    assertSame(earlier, thrown);
                    assertEquals(1, earlier.getSuppressed().length);
                    assertTrue(earlier.getSuppressed()[0] instanceof InterruptedException);
                    assertTrue(finished.get(), "returned while a later task was still running");
                    assertTrue(Thread.currentThread().isInterrupted(), "must restore the interrupt status");
                } finally {
                    Thread.interrupted();
                }

                // Interrupted while awaiting the first, still running, task: the interruption comes first and that task's
                // own failure, reported once it has completed, is attached to it.
                final SQLException laterFailure = new SQLException("running task");
                final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                    Thread.sleep(300);
                    throw laterFailure;
                }, executor));

                Thread.currentThread().interrupt();

                try {
                    final com.landawn.abacus.exception.UncheckedInterruptedException thrown = assertThrows(
                            com.landawn.abacus.exception.UncheckedInterruptedException.class, () -> {
                                if (unchecked) {
                                    DaoUtil.uncheckedComplete(runs);
                                } else {
                                    DaoUtil.complete(runs);
                                }
                            });
                    assertTrue(thrown.getCause() instanceof InterruptedException);
                    assertEquals(1, thrown.getCause().getSuppressed().length);
                    assertSame(laterFailure, thrown.getCause().getSuppressed()[0]);
                    assertTrue(Thread.currentThread().isInterrupted(), "must restore the interrupt status");
                } finally {
                    Thread.interrupted();
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // The sum is computed only after every future has completed, so a failed future takes priority over a successful
    // one that returned null (even an earlier one); the NullPointerException is thrown only when no future failed.
    @Test
    public void testCompleteSum_NullResultFailsOnlyWhenNoFutureFailed() {
        final SQLException later = new SQLException("later task");
        final List<ContinuableFuture<Integer>> withFailure = List.of(ContinuableFuture.<Integer> completed(null), ContinuableFuture.<Integer> call(() -> {
            throw later;
        }, Runnable::run));

        assertSame(later, assertThrows(SQLException.class, () -> DaoUtil.completeSum(withFailure)));
        assertSame(later, assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedCompleteSum(withFailure)).getCause());

        final List<ContinuableFuture<Integer>> withoutFailure = List.of(ContinuableFuture.completed(2), ContinuableFuture.<Integer> completed(null));

        assertThrows(NullPointerException.class, () -> DaoUtil.completeSum(withoutFailure));
        assertThrows(NullPointerException.class, () -> DaoUtil.uncheckedCompleteSum(withoutFailure));
    }

    @Test
    public void testCompleteSum_ThrowsOnOverflow() {
        final List<ContinuableFuture<Integer>> futures = Arrays.asList(ContinuableFuture.completed(Integer.MAX_VALUE), ContinuableFuture.completed(1));

        assertThrows(ArithmeticException.class, () -> DaoUtil.completeSum(futures));
    }

    @Test
    public void testUncheckedComplete_Failure() {
        ContinuableFuture<Void> failed = ContinuableFuture.run(() -> {
            throw new UncheckedSQLException(new SQLException("test"));
        });
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(List.of(failed)));
    }

    @Test
    public void testComplete_Failure() {
        ContinuableFuture<Void> failed = ContinuableFuture.run(() -> {
            throw new SQLException("test");
        });
        assertThrows(SQLException.class, () -> DaoUtil.complete(List.of(failed)));
    }

    @Test
    public void testThrowUncheckedSQLException_WithSQLExceptionCause() {
        final Exception ex = new RuntimeException(new SQLException("inner"));
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.throwUncheckedSQLException.accept(ex));
    }

    @Test
    public void testThrowUncheckedSQLException_WithRuntimeException() {
        final Exception ex = new IllegalArgumentException("not sql");
        assertThrows(RuntimeException.class, () -> DaoUtil.throwUncheckedSQLException.accept(ex));
    }

    @Test
    public void testThrowSQLExceptionAction_WithSQLExceptionCause() {
        final Exception ex = new RuntimeException(new SQLException("inner"));
        assertThrows(SQLException.class, () -> DaoUtil.throwSQLExceptionAction.accept(ex));
    }

    @Test
    public void testThrowSQLExceptionAction_WithRuntimeException() {
        final Exception ex = new IllegalArgumentException("not sql");
        assertThrows(RuntimeException.class, () -> DaoUtil.throwSQLExceptionAction.accept(ex));
    }

    @Test
    public void testUncheckedComplete_WithSQLExceptionCause() {
        final ContinuableFuture<Void> failed = ContinuableFuture.run(() -> {
            throw new RuntimeException(new SQLException("cause"));
        });
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(List.of(failed)));
    }

    @Test
    public void testComplete_WithSQLExceptionCause() {
        final ContinuableFuture<Void> failed = ContinuableFuture.run(() -> {
            throw new RuntimeException(new SQLException("cause"));
        });
        assertThrows(SQLException.class, () -> DaoUtil.complete(List.of(failed)));
    }

    // CrudJoinEntityHelper without CrudDao — exercises the throw branch (line 277-278).
    interface OnlyCrudJoinHelper extends CrudJoinEntityHelper<Object, Long, TestCrudJoinDao> {
    }

    @Test
    public void testGetCrudDao_NotCrudDao_Throws() {
        final OnlyCrudJoinHelper helper = Mockito.mock(OnlyCrudJoinHelper.class);
        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getCrudReadOps(helper));
    }

    // UncheckedCrudJoinEntityHelper without UncheckedCrudDao — exercises throw branch (line 386-387).
    interface OnlyUncheckedCrudJoinHelper extends UncheckedCrudJoinEntityHelper<Object, Long, TestUncheckedCrudJoinDao> {
    }

    @Test
    public void testGetCrudDao_NotUncheckedCrudDao_Throws() {
        final OnlyUncheckedCrudJoinHelper helper = Mockito.mock(OnlyUncheckedCrudJoinHelper.class);
        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getCrudReadOps(helper));
    }

    // uncheckedCompleteSum throws UncheckedSQLException when a future fails (line 493).
    @Test
    public void testUncheckedCompleteSum_FailureWraps() {
        final ContinuableFuture<Integer> failed = ContinuableFuture.call(() -> {
            throw new SQLException("boom");
        });
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedCompleteSum(List.of(failed)));
    }

    // completeSum throws SQLException when a future fails (line 567).
    @Test
    public void testCompleteSum_FailureWraps() {
        final ContinuableFuture<Integer> failed = ContinuableFuture.call(() -> {
            throw new SQLException("boom");
        });
        assertThrows(SQLException.class, () -> DaoUtil.completeSum(List.of(failed)));
    }

    // throwUncheckedSQLException with a direct SQLException — exercises line 402.
    @Test
    public void testThrowUncheckedSQLException_DirectSQLException() {
        final SQLException sql = new SQLException("direct");
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.throwUncheckedSQLException.accept(sql));
    }

    // getDaoPreparedQueryFunc — PSC, PAC, PLC, PSB code paths (lines 672-723).

    static final class DemoBean {
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    interface PscDao extends Dao<DemoBean, PscDao> {
    }

    interface PacDao extends Dao<DemoBean, PacDao> {
    }

    interface PlcDao extends Dao<DemoBean, PlcDao> {
    }

    interface PsbDao extends Dao<DemoBean, PsbDao> {
    }

    //    @Test
    //    public void testGetDaoPreparedQueryFunc_Psc() {
    //        final PscDao dao = Mockito.mock(PscDao.class);
    //        Mockito.when(dao.targetEntityClass()).thenReturn((Class) DemoBean.class);
    //        Mockito.when(dao.dsl()).thenReturn(PSC);
    //
    //        final var pair = DaoUtil.getDaoPreparedQueryFunc(dao);
    //        assertNotNull(pair._1);
    //        assertNotNull(pair._2);
    //    }
    //
    //    @Test
    //    public void testGetDaoPreparedQueryFunc_Pac() {
    //        final PacDao dao = Mockito.mock(PacDao.class);
    //        Mockito.when(dao.targetEntityClass()).thenReturn((Class) DemoBean.class);
    //        Mockito.when(dao.dsl()).thenReturn(PAC);
    //
    //        final var pair = DaoUtil.getDaoPreparedQueryFunc(dao);
    //        assertNotNull(pair._1);
    //        assertNotNull(pair._2);
    //    }
    //
    //    @Test
    //    public void testGetDaoPreparedQueryFunc_Plc() {
    //        final PlcDao dao = Mockito.mock(PlcDao.class);
    //        Mockito.when(dao.targetEntityClass()).thenReturn((Class) DemoBean.class);
    //        Mockito.when(dao.dsl()).thenReturn(PLC);
    //
    //        final var pair = DaoUtil.getDaoPreparedQueryFunc(dao);
    //        assertNotNull(pair._1);
    //        assertNotNull(pair._2);
    //    }
    //
    //    @Test
    //    public void testGetDaoPreparedQueryFunc_Psb() {
    //        final PsbDao dao = Mockito.mock(PsbDao.class);
    //        Mockito.when(dao.targetEntityClass()).thenReturn((Class) DemoBean.class);
    //        Mockito.when(dao.dsl()).thenReturn(PSB);
    //
    //        final var pair = DaoUtil.getDaoPreparedQueryFunc(dao);
    //        assertNotNull(pair._1);
    //        assertNotNull(pair._2);
    //    }
    //
    //    // PSC builder lambdas — apply() actually executes prepareQueryFunc / prepareNamedQueryFunc
    //    // (lines 632-650, 652-670, 673-683).
    //    @Test
    //    public void testGetDaoPreparedQueryFunc_PscApply_BuildsRealSql() throws SQLException {
    //        final PscDao dao = Mockito.mock(PscDao.class);
    //        Mockito.when(dao.targetEntityClass()).thenReturn((Class) DemoBean.class);
    //        Mockito.when(dao.dsl()).thenReturn(PSC);
    //        final javax.sql.DataSource ds = Mockito.mock(javax.sql.DataSource.class);
    //        final java.sql.Connection conn = Mockito.mock(java.sql.Connection.class);
    //        final java.sql.PreparedStatement stmt = Mockito.mock(java.sql.PreparedStatement.class);
    //        final java.sql.DatabaseMetaData md = Mockito.mock(java.sql.DatabaseMetaData.class);
    //
    //        Mockito.when(dao.dataSource()).thenReturn(ds);
    //        Mockito.when(ds.getConnection()).thenReturn(conn);
    //        Mockito.when(conn.getMetaData()).thenReturn(md);
    //        Mockito.when(md.getDatabaseProductName()).thenReturn("MySQL");
    //        Mockito.when(md.getDatabaseProductVersion()).thenReturn("8.0");
    //        Mockito.when(conn.prepareStatement(Mockito.anyString())).thenReturn(stmt);
    //
    //        final var pair = DaoUtil.getDaoPreparedQueryFunc(dao);
    //        final com.landawn.abacus.query.condition.Condition cond = com.landawn.abacus.query.Filters.eq("id", 1L);
    //
    //        final com.landawn.abacus.jdbc.PreparedQuery pq = pair._1.apply(null, cond);
    //        assertNotNull(pq);
    //
    //        final com.landawn.abacus.jdbc.NamedQuery nq = pair._2.apply(null, cond);
    //        assertNotNull(nq);
    //    }

    @Test
    public void testGetRefreshSelectPropNamesNullInput() {
        final Collection<String> result = DaoUtil.getRefreshSelectPropNames(null, Arrays.asList("id", "version"));
        assertNotNull(result);
        assertTrue(result.contains("id"));
        assertTrue(result.contains("version"));
    }

    @Test
    public void testIsSelectQueryDoesNotThrow() {
        assertFalse(SqlParser.isSelectQuery(null));
        assertFalse(SqlParser.isSelectQuery(""));
        assertTrue(SqlParser.isSelectQuery("SELECT * FROM t"));
        assertFalse(SqlParser.isSelectQuery("INSERT INTO t VALUES(1)"));
    }

    @Test
    public void testIsInsertQueryDoesNotThrow() {
        assertFalse(SqlParser.isInsertQuery(null));
        assertFalse(SqlParser.isInsertQuery(""));
        assertTrue(SqlParser.isInsertQuery("INSERT INTO t VALUES(1)"));
        assertFalse(SqlParser.isInsertQuery("SELECT * FROM t"));
    }

    // SQL keyword parsing edge cases: non-letter leading characters (line 910)
    @Test
    public void testIsSelectQuery_NonLetterSql() {
        assertFalse(SqlParser.isSelectQuery("123 SELECT * FROM t"));
        assertFalse(SqlParser.isSelectQuery("_abc SELECT * FROM t"));
        assertFalse(SqlParser.isSelectQuery("-- comment\n123"));
    }

    @Test
    public void testIsInsertQuery_NonLetterSql() {
        assertFalse(SqlParser.isInsertQuery("123 INSERT INTO t VALUES(1)"));
    }

    // WITH clause with no final DML keyword (lines 936, 975)
    @Test
    public void testIsSelectQuery_CteNoFinalKeyword() {
        assertFalse(SqlParser.isSelectQuery("WITH cte AS (SELECT 1)"));
        assertFalse(SqlParser.isInsertQuery("WITH cte AS (SELECT 1)"));
    }

    @Test
    public void testIsSelectQuery_CteNoFinalKeyword_WithRecursive() {
        assertFalse(SqlParser.isSelectQuery("WITH RECURSIVE cte AS (SELECT 1)"));
        assertFalse(SqlParser.isInsertQuery("WITH RECURSIVE cte AS (SELECT 1)"));
    }

    // WITH clause containing DML keywords in CTE body — exercises isQueryKeyword branches (line 979) and depth tracking (line 953)
    @Test
    public void testIsSelectQuery_CteWithNestedUpdate() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (UPDATE t SET x=1 RETURNING *) SELECT * FROM cte"));
    }

    @Test
    public void testIsSelectQuery_CteWithNestedDelete() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (DELETE FROM t WHERE id=1 RETURNING *) SELECT * FROM cte"));
    }

    @Test
    public void testIsInsertQuery_CteWithNestedMerge() {
        assertTrue(
                SqlParser.isInsertQuery("WITH cte AS (MERGE INTO t USING s ON t.id=s.id WHEN MATCHED THEN UPDATE SET x=1) INSERT INTO t2 SELECT * FROM cte"));
    }

    @Test
    public void testisReadOrInsertQuery_AllowsPlainInsertAndDoNothing() {
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log(id, message) VALUES (1, 'created')"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO users(id, name) VALUES (1, 'a') ON CONFLICT (id) DO NOTHING"));
    }

    @Test
    public void testisReadOrInsertQuery_RejectsInsertConflictUpdateClauses() {
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO users(id, name) VALUES (1, 'a') ON DUPLICATE KEY UPDATE name = VALUES(name)"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO users(id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET name = excluded.name"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT OR REPLACE INTO users(id, name) VALUES (1, 'a')"));
    }

    @Test
    public void testisReadOrInsertQuery_IgnoresQuotedConflictUpdateText() {
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log(message) VALUES ('ON DUPLICATE KEY UPDATE name = VALUES(name)')"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log(message) VALUES ('ON CONFLICT DO UPDATE')"));
    }

    @Test
    public void testIsReadOnlyQuery_RejectsSelectInto() {
        assertFalse(SqlParser.isReadOnlyQuery("SELECT * INTO user_copy FROM users"));
        assertFalse(SqlParser.isReadOnlyQuery("WITH src AS (SELECT * FROM users) SELECT * INTO user_copy FROM src"));
        assertTrue(SqlParser.isReadOnlyQuery("SELECT 'INTO' AS keyword_text FROM users"));
        assertTrue(SqlParser.isReadOnlyQuery("SELECT [INTO] FROM users"));
        assertTrue(SqlParser.isReadOnlyQuery("SELECT into_column FROM users"));
    }

    @Test
    public void testisReadOrInsertQuery_RejectsSelectIntoAndInsertOverwrite() {
        assertFalse(SqlParser.isReadOrInsertQuery("SELECT * INTO user_copy FROM users"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT OVERWRITE TABLE users SELECT * FROM staging_users"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log(message) VALUES ('INSERT OVERWRITE TABLE users')"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log([INSERT OVERWRITE]) VALUES (1)"));
    }

    @Test
    public void testIsReadOnlyQuery_IgnoresBracketQuotedMutationKeywords() {
        assertTrue(SqlParser.isReadOnlyQuery("SELECT [DELETE], [UPDATE], [MERGE] FROM [INSERT]"));
        assertTrue(SqlParser.isReadOnlyQuery("WITH [DELETE] AS (SELECT 1) SELECT * FROM [DELETE]"));
        assertFalse(SqlParser.isReadOnlyQuery("SELECT [DELETE] FROM audit_log; DELETE FROM audit_log"));
    }

    @Test
    public void testisReadOrInsertQuery_IgnoresBracketQuotedConflictUpdateText() {
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log([DO], [UPDATE]) VALUES (1, 2)"));
        assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log([DO UPDATE]) VALUES (1)"));
        assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO users(id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET name = excluded.name"));
    }

    // Backtick-quoted identifiers in WITH clause exercises quote-type branch (line 941)
    @Test
    public void testIsSelectQuery_CteWithBacktickQuotes() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (SELECT `col` FROM `tbl`) SELECT * FROM cte"));
    }

    @Test
    public void testIsInsertQuery_CteWithBacktickQuotes() {
        assertTrue(SqlParser.isInsertQuery("WITH cte AS (SELECT `col` FROM `tbl`) INSERT INTO t2 SELECT * FROM cte"));
    }

    // CTE with parenthesized sub-expressions at different depths
    @Test
    public void testIsSelectQuery_CteWithNestedParens() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (SELECT x FROM (SELECT 1 AS x) sub WHERE x > 0) SELECT * FROM cte"));
    }

    // A query wrapped in leading parentheses must still be classified by its leading verb.
    // Regression for getLeadingQueryKeyword treating a leading '(' as "no keyword".
    @Test
    public void testIsSelectQuery_LeadingParenthesis() {
        assertTrue(SqlParser.isSelectQuery("(SELECT 1)"));
        assertTrue(SqlParser.isSelectQuery("(SELECT a FROM t1) UNION ALL (SELECT a FROM t2)"));
        assertTrue(SqlParser.isSelectQuery("((SELECT 1))"));
        assertTrue(SqlParser.isSelectQuery("  ( SELECT 1 )"));
        assertTrue(SqlParser.isSelectQuery("-- comment\n(SELECT 1)"));
        assertTrue(SqlParser.isSelectQuery("/* block */ (SELECT id FROM users)"));
        // Still not a SELECT when the wrapped verb is something else.
        assertFalse(SqlParser.isSelectQuery("(UPDATE t SET x = 1)"));
    }

    @Test
    public void testIsReadOnlyQuery_LeadingParenthesis() {
        assertTrue(SqlParser.isReadOrInsertQuery("(SELECT 1)"));
        assertTrue(SqlParser.isReadOnlyQuery("(SELECT a FROM t1) UNION ALL (SELECT a FROM t2)"));
    }

    @Test
    public void testisReadOrInsertQuery_LeadingParenthesis() {
        assertTrue(SqlParser.isReadOrInsertQuery("(SELECT 1)"));
        assertTrue(SqlParser.isReadOrInsertQuery("(SELECT a FROM t1) UNION ALL (SELECT a FROM t2)"));
    }

    @Test
    public void testIsInsertQuery_LeadingParenthesis() {
        assertTrue(SqlParser.isInsertQuery("(INSERT INTO t VALUES (1))"));
        assertFalse(SqlParser.isInsertQuery("(SELECT 1)"));
    }

    // getEntityJoinInfo delegation (line 1097)
    @Test
    public void testGetEntityJoinInfo() {
        final var result = DaoUtil.getEntityJoinInfo(SimpleEntity.class, SimpleEntity.class, "simple_entity");
        assertNotNull(result);
        assertEquals(0, result.size());
    }

    // getJoinEntityPropNamesByType delegation (line 1138)
    @Test
    public void testGetJoinEntityPropNamesByType() {
        final var result = DaoUtil.getJoinEntityPropNamesByType(SimpleEntity.class, SimpleEntity.class, "simple_entity", String.class);
        assertNotNull(result);
        assertEquals(0, result.size());
    }

    interface CustomDao extends Dao<DemoBean, CustomDao> {
    }

    // Shell-comment (#) in skipLeadingWhitespaceAndComments exercises the continue at line 1019.
    @Test
    public void testIsSelectQuery_ShellComment() {
        assertTrue(SqlParser.isSelectQuery("# comment\nSELECT * FROM t"));
    }

    @Test
    public void testIsInsertQuery_ShellComment() {
        assertTrue(SqlParser.isInsertQuery("# comment\nINSERT INTO t VALUES(1)"));
    }

    // Backslash-escaped quote inside a CTE quoted literal exercises skipQuotedLiteral lines 1036-1038.
    @Test
    public void testIsSelectQuery_CteWithBackslashEscapedQuote() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (SELECT 'it\\'s' AS name) SELECT * FROM cte"));
    }

    @Test
    public void testIsInsertQuery_CteWithBackslashEscapedQuote() {
        assertTrue(SqlParser.isInsertQuery("WITH cte AS (SELECT 'it\\'s' AS name) INSERT INTO t SELECT * FROM cte"));
    }

    // Backslash at end of quoted literal exercises the break at line 1038.
    @Test
    public void testIsSelectQuery_CteWithBackslashAtEndOfQuote() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (SELECT 'test\\' AS name) SELECT * FROM cte"));
    }

    // Doubled-quote escape (SQL standard) inside a CTE exercises skipQuotedLiteral line 1043.
    @Test
    public void testIsSelectQuery_CteWithDoubledQuoteEscape() {
        assertTrue(SqlParser.isSelectQuery("WITH cte AS (SELECT 'it''s' AS name) SELECT * FROM cte"));
    }

    @Test
    public void testIsInsertQuery_CteWithDoubledQuoteEscape() {
        assertTrue(SqlParser.isInsertQuery("WITH cte AS (SELECT 'it''s' AS name) INSERT INTO t SELECT * FROM cte"));
    }

    // generateId delegates to CrudInsertOps#generateId(). The default generateId()
    // throws UnsupportedOperationException, so a DAO that overrides it (here a stub) is required to reach
    // the cast-and-invoke line.
    @Test
    public void testGenerateId_DelegatesToCrudInsertOps() throws SQLException {
        final TestCrudJoinDao dao = Mockito.mock(TestCrudJoinDao.class);
        Mockito.when(dao.generateId()).thenReturn(777L);

        assertEquals(777L, DaoUtil.generateId(dao));
    }

    public static final class CustomColumnJoinSource {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("custom_uid")
        private Long userId;

        private String name;

        @com.landawn.abacus.annotation.JoinedBy("userId=ownerId")
        private List<CustomColumnJoinChild> items;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public List<CustomColumnJoinChild> getItems() {
            return items;
        }

        public void setItems(final List<CustomColumnJoinChild> items) {
            this.items = items;
        }

        public String getComputedSummary() {
            return userId + ":" + name;
        }
    }

    public static final class CustomColumnJoinChild {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    interface CustomColumnJoinDao extends Dao<CustomColumnJoinSource, CustomColumnJoinDao>, JoinEntityHelper<CustomColumnJoinSource, CustomColumnJoinDao> {
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testIncludeSourceJoinPropNames_RecognizesCaseVariantAndCustomColumnNames() {
        final CustomColumnJoinDao dao = Mockito.mock(CustomColumnJoinDao.class);
        Mockito.when(dao.targetDaoInterface()).thenReturn((Class) CustomColumnJoinDao.class);
        Mockito.when(dao.targetEntityClass()).thenReturn(CustomColumnJoinSource.class);
        Mockito.when(dao.targetTableName()).thenReturn("custom_column_join_source");

        for (final List<String> alreadySelected : List.of(List.of("userId", "name"), List.of("USERID", "name"), List.of("custom_uid", "name"),
                List.of("CUSTOM_UID", "name"))) {
            assertSame(alreadySelected, DaoUtil.includeSourceJoinPropNames(dao, alreadySelected, CustomColumnJoinChild.class));
            assertSame(alreadySelected, DaoUtil.includeSourceJoinPropNames(dao, alreadySelected, List.of(CustomColumnJoinChild.class)));
            assertSame(alreadySelected, DaoUtil.includeAllSourceJoinPropNames(dao, alreadySelected));
        }

        final List<String> missingKey = List.of("name");
        assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, missingKey, CustomColumnJoinChild.class));
        assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, missingKey, List.of(CustomColumnJoinChild.class)));
        assertEquals(List.of("name", "userId"), DaoUtil.includeAllSourceJoinPropNames(dao, missingKey));
        assertEquals(List.of("name"), missingKey, "caller selection must not be mutated");
    }

    public static final class OwnerColumnJoinSource {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("owner")
        private Long userId;

        @com.landawn.abacus.annotation.Column("owner_name")
        private String owner;

        @com.landawn.abacus.annotation.JoinedBy("userId=ownerId")
        private List<CustomColumnJoinChild> items;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getOwner() {
            return owner;
        }

        public void setOwner(final String owner) {
            this.owner = owner;
        }

        public List<CustomColumnJoinChild> getItems() {
            return items;
        }

        public void setItems(final List<CustomColumnJoinChild> items) {
            this.items = items;
        }
    }

    interface OwnerColumnJoinDao extends Dao<OwnerColumnJoinSource, OwnerColumnJoinDao>, JoinEntityHelper<OwnerColumnJoinSource, OwnerColumnJoinDao> {
    }

    // A selected name that is another property ("owner") must not count as the join key whose column name it equals.
    @SuppressWarnings("deprecation")
    @Test
    public void testIncludeSourceJoinPropNames_OtherPropertyNamedLikeJoinKeyColumn() {
        final OwnerColumnJoinDao dao = Mockito.mock(OwnerColumnJoinDao.class);
        Mockito.when(dao.targetDaoInterface()).thenReturn((Class) OwnerColumnJoinDao.class);
        Mockito.when(dao.targetEntityClass()).thenReturn(OwnerColumnJoinSource.class);
        Mockito.when(dao.targetTableName()).thenReturn("owner_column_join_source");

        for (final List<String> otherProp : List.of(List.of("owner"), List.of("OWNER"), List.of("owner_name"))) {
            final List<String> expected = new java.util.ArrayList<>(otherProp);
            expected.add("userId");
            assertEquals(expected, DaoUtil.includeSourceJoinPropNames(dao, otherProp, CustomColumnJoinChild.class));
            assertEquals(expected, DaoUtil.includeSourceJoinPropNames(dao, otherProp, List.of(CustomColumnJoinChild.class)));
            assertEquals(expected, DaoUtil.includeAllSourceJoinPropNames(dao, otherProp));
        }

        for (final List<String> keySelected : List.of(List.of("userId", "owner"), List.of("USERID", "owner"))) {
            assertSame(keySelected, DaoUtil.includeSourceJoinPropNames(dao, keySelected, CustomColumnJoinChild.class));
            assertSame(keySelected, DaoUtil.includeAllSourceJoinPropNames(dao, keySelected));
        }
    }

    @Test
    public void testDeeplyNestedCarrierUnwrappingAndSuppressedTransfer() {
        final SQLException sqlCause = new SQLException("deep sql failure");
        final SQLException innerSuppressed = new SQLException("inner suppressed");
        final RuntimeException middle = new RuntimeException(sqlCause);
        middle.addSuppressed(innerSuppressed);
        final java.lang.reflect.InvocationTargetException ite = new java.lang.reflect.InvocationTargetException(
                new java.lang.reflect.UndeclaredThrowableException(middle));
        final SQLException outerLater = new SQLException("later task failure");

        final SQLException checkedThrown = assertThrows(SQLException.class, () -> DaoUtil.complete(List.of(ContinuableFuture.call(() -> {
            throw ite;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw outerLater;
        }, Runnable::run))));
        assertSame(sqlCause, checkedThrown);
        assertTrue(Arrays.asList(checkedThrown.getSuppressed()).contains(innerSuppressed));
        assertTrue(Arrays.asList(checkedThrown.getSuppressed()).contains(outerLater));

        final SQLException sqlCause2 = new SQLException("deep unchecked sql failure");
        final SQLException innerSuppressed2 = new SQLException("inner suppressed 2");
        final RuntimeException middle2 = new RuntimeException(sqlCause2);
        middle2.addSuppressed(innerSuppressed2);
        final java.lang.reflect.InvocationTargetException ite2 = new java.lang.reflect.InvocationTargetException(
                new java.lang.reflect.UndeclaredThrowableException(middle2));

        final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                () -> DaoUtil.uncheckedComplete(List.of(ContinuableFuture.call(() -> {
                    throw ite2;
                }, Runnable::run), ContinuableFuture.run(() -> {
                    throw outerLater;
                }, Runnable::run))));
        assertSame(sqlCause2, uncheckedThrown.getCause());
        assertTrue(Arrays.asList(sqlCause2.getSuppressed()).contains(innerSuppressed2));
        assertTrue(Arrays.asList(sqlCause2.getSuppressed()).contains(outerLater));
    }

    // BUG FIX: once the carriers were unwrapped, an Error a task threw whose cause is an SQLException
    // (new AssertionError("...", sqlEx)) took the "cause is an SQLException" branch: the completion methods threw the
    // SQLException (or an UncheckedSQLException around it) instead of the Error, contradicting "an Error a future's task
    // threw is rethrown as itself". The Error is rethrown again, with the later failures suppressed on it.
    @Test
    public void testCompletionMethodsRethrowTaskErrorCarryingSQLExceptionAsItself() {
        for (int wrapped = 0; wrapped < 2; wrapped++) {
            for (int variant = 0; variant < 4; variant++) {
                final int v = variant;
                final SQLException sqlCause = new SQLException("sql cause of the error");
                final AssertionError error = new AssertionError("first task", sqlCause);
                // Thrown directly (reported as the ExecutionException carrying it) or inside an InvocationTargetException.
                final boolean viaInvocationTarget = wrapped == 1;
                final SQLException later = new SQLException("later task");
                final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                    if (viaInvocationTarget) {
                        throw new java.lang.reflect.InvocationTargetException(error);
                    }

                    throw error;
                }, Runnable::run), ContinuableFuture.run(() -> {
                    throw later;
                }, Runnable::run));
                final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                    if (viaInvocationTarget) {
                        throw new java.lang.reflect.InvocationTargetException(error);
                    }

                    throw error;
                }, Runnable::run), ContinuableFuture.call(() -> {
                    throw later;
                }, Runnable::run));

                final AssertionError thrown = assertThrows(AssertionError.class, () -> {
                    switch (v) {
                        case 0 -> DaoUtil.complete(runs);
                        case 1 -> DaoUtil.uncheckedComplete(runs);
                        case 2 -> DaoUtil.completeSum(calls);
                        default -> DaoUtil.uncheckedCompleteSum(calls);
                    }
                });

                final String context = "invocation target " + viaInvocationTarget + ", variant " + v;
                assertSame(error, thrown, context);
                assertSame(sqlCause, thrown.getCause(), context);
                assertTrue(Arrays.asList(thrown.getSuppressed()).contains(later), context);
                assertEquals(0, sqlCause.getSuppressed().length, context);
            }
        }
    }

    @com.landawn.abacus.annotation.Entity
    public static final class ReadOnlyPropEntity {
        @com.landawn.abacus.annotation.Id
        private Long userId;
        private String name;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getComputedSummary() {
            return userId + ":" + name;
        }

        public boolean isNamed() {
            return name != null && !name.isEmpty();
        }
    }

    @Test
    public void testMergeIgnoredPropNames_IncludesReadOnlyProperties() {
        final java.util.Set<String> ignored = DaoUtil.mergeIgnoredPropNames(ReadOnlyPropEntity.class, List.of("userId"), List.of("name"));

        assertTrue(ignored.contains("userId"));
        assertTrue(ignored.contains("name"));
        assertTrue(ignored.contains("computedSummary"));
        assertTrue(ignored.contains("named"));
    }
}
