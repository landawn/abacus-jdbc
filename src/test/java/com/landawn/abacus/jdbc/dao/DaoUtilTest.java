package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.annotation.Query;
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
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Wrapper;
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
    void testIsJoinEntityDeleteOps() {
        assertTrue(DaoUtil.isJoinEntityDeleteOps(JoinEntityDeleteOps.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(JoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(CrudJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(UncheckedJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityDeleteOps(UncheckedCrudJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(JoinEntityReadOps.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(ReadOnlyJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(ReadOnlyCrudJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(UncheckedReadOnlyJoinEntityHelper.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(CrudDao.class));
        assertFalse(DaoUtil.isJoinEntityDeleteOps(Object.class));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityDeleteOps(null));
    }

    @Test
    public void testIsJoinEntityHelperDeclaringClassAndSelectedProperty() {
        for (final Class<?> joinClass : List.of(JoinEntityBase.class, JoinEntityReadOps.class, JoinEntityDeleteOps.class, CrudJoinEntityReadOps.class,
                UncheckedJoinEntityReadOps.class, UncheckedJoinEntityDeleteOps.class, UncheckedCrudJoinEntityReadOps.class, JoinEntityHelper.class,
                UncheckedJoinEntityHelper.class, CrudJoinEntityHelper.class, UncheckedCrudJoinEntityHelper.class, ReadOnlyJoinEntityHelper.class,
                UncheckedReadOnlyJoinEntityHelper.class, ReadOnlyCrudJoinEntityHelper.class, UncheckedReadOnlyCrudJoinEntityHelper.class)) {
            assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(joinClass), "Expected true for " + joinClass.getSimpleName());
        }
        assertFalse(DaoUtil.isJoinEntityHelperDeclaringClass(Dao.class));
        assertFalse(DaoUtil.isJoinEntityHelperDeclaringClass(CrudDao.class));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityHelperDeclaringClass(null));

        // selectedProperty zero-allocation code-point validation
        final BeanInfo bean = ParserUtil.getBeanInfo(SimpleEntity.class);
        assertNotNull(DaoUtil.selectedProperty(bean, "name"));
        assertNotNull(DaoUtil.selectedProperty(bean, "NAME"));
        assertNull(DaoUtil.selectedProperty(bean, null));
        assertNull(DaoUtil.selectedProperty(bean, ""));
        assertNull(DaoUtil.selectedProperty(bean, "  "));
        assertNull(DaoUtil.selectedProperty(bean, "count(*)"));
        assertNull(DaoUtil.selectedProperty(bean, "name + 1"));
        // Supplementary Unicode code point (not an entity property, must not throw or corrupt surrogate pairs)
        assertNull(DaoUtil.selectedProperty(bean, "name\uD83D\uDE00"));
    }

    @Test
    public void testColumnMapperFallsBackToObjectForNullAndNonBeanEntityClass() {
        final PinnedSimpleDao nullEntityDao = mock(PinnedSimpleDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(nullEntityDao).targetEntityClass();

        final StringTargetDao nonBeanDao = mock(StringTargetDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(nonBeanDao).targetEntityClass();

        assertSame(ColumnOne.getObject(), DaoUtil.columnMapper(nullEntityDao, "name"));
        assertSame(ColumnOne.getObject(), DaoUtil.columnMapper(nonBeanDao, "value"));
    }

    @Test
    public void testGetReadOpsRequiresUncheckedReadOpsForUncheckedJoinDeleteOps() {
        final UncheckedJoinOnlyHelper deleteOnlyHelper = mock(UncheckedJoinOnlyHelper.class);
        final UnsupportedOperationException uoe1 = assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(deleteOnlyHelper));
        assertTrue(uoe1.getMessage().contains("UncheckedReadOps"), uoe1.getMessage());

        final UncheckedJoinOnlyHelper deleteWithCheckedRead = mock(UncheckedJoinOnlyHelper.class,
                withSettings().extraInterfaces(CheckedReadOnlyParentDao.class));
        final UnsupportedOperationException uoe2 = assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(deleteWithCheckedRead));
        assertTrue(uoe2.getMessage().contains("UncheckedReadOps"), uoe2.getMessage());

        final JoinObserverParentUncheckedDao fullUnchecked = mock(JoinObserverParentUncheckedDao.class);
        assertSame(fullUnchecked, DaoUtil.getReadOps(fullUnchecked));
    }

    @Test
    public void testMissingJoinKeyValidationChecksEveryAbsentOwnerAndAllowsDelegationWithoutMetadata() {
        final JoinObserverParentDao dao = mock(JoinObserverParentDao.class);
        final JoinObserverParent valid = new JoinObserverParent(1L);
        final JoinObserverParent invalid = new JoinObserverParent(null);
        final List<String> absent = new ArrayList<>();
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(valid), absent));
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), valid, absent));
        doReturn(JoinObserverParentDao.class).when(dao).targetDaoInterface();
        doReturn(JoinObserverParent.class).when(dao).targetEntityClass();
        doReturn("join_observer_parent").when(dao).targetTableName();
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(valid, invalid), absent));
        absent.clear();
        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("id"), List.of(valid, invalid), absent));
        assertEquals(List.of("id"), absent);
    }

    // ==================== DataSource Pinning & Join Delete Observer ====================

    @Test
    public void testIsReadingJoinParent_NullReturnsFalse() {
        assertFalse(DaoUtil.isReadingJoinParent(null));
    }

    @Test
    public void testPinnedDataSourceNestedAndExceptionHygiene() throws Exception {
        final PinnedSimpleDao dao1 = mock(PinnedSimpleDao.class);
        final PinnedSimpleDao dao2 = mock(PinnedSimpleDao.class);
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final DataSource ds3 = mock(DataSource.class);

        assertNull(DaoUtil.pinnedDataSource(null));
        assertNull(DaoUtil.pinnedDataSource(dao1));

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(null, ds1, () -> "x"));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(dao1, null, () -> "x"));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(dao1, ds1, null));

        final String result = DaoUtil.withPinnedDataSource(dao1, ds1, () -> {
            assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
            assertNull(DaoUtil.pinnedDataSource(dao2));

            return DaoUtil.withPinnedDataSource(dao2, ds2, () -> {
                assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
                assertSame(ds2, DaoUtil.pinnedDataSource(dao2));

                return DaoUtil.withPinnedDataSource(dao1, ds3, () -> {
                    assertSame(ds3, DaoUtil.pinnedDataSource(dao1));
                    assertSame(ds2, DaoUtil.pinnedDataSource(dao2));
                    return "ok";
                });
            });
        });

        assertEquals("ok", result);
        assertNull(DaoUtil.pinnedDataSource(dao1));
        assertNull(DaoUtil.pinnedDataSource(dao2));

        // Exception unwinds and clears the ThreadLocal cleanly.
        assertThrows(SQLException.class, () -> DaoUtil.withPinnedDataSource(dao1, ds1, () -> {
            assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
            throw new SQLException("boom");
        }));
        assertNull(DaoUtil.pinnedDataSource(dao1));

        final Field tlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
        tlField.setAccessible(true);
        assertNull(((ThreadLocal<?>) tlField.get(null)).get());
    }

    @Test
    public void testWithJoinDeleteObserver_RejectsNullArguments() {
        final PinnedSimpleDao dao = mock(PinnedSimpleDao.class);
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(null, (n, c, ds) -> {
        }, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(dao, null, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(dao, (n, c, ds) -> {
        }, null));
    }

    @Test
    public void testNestedJoinDeletesRestoreTheCallingObserverAfterFailure() throws SQLException {
        final JoinObserverParentDao first = mock(JoinObserverParentDao.class);
        final JoinObserverParentDao other = mock(JoinObserverParentDao.class);
        final List<String> outer = new ArrayList<>();
        final List<String> inner = new ArrayList<>();
        final SQLException failure = new SQLException("worker failed");

        final DataSource route = mock(DataSource.class);
        final int result = DaoUtil.withJoinDeleteObserver(first, (names, count, source) -> {
            assertSame(route, source);
            assertEquals(1, count);
            outer.addAll(names);
        }, () -> {
            DaoUtil.completedJoinDeletes(first, () -> List.of("before"), 1, route, null);
            DaoUtil.completedJoinDeletes(other, () -> List.of("ignored"), 1, route, null);
            assertSame(failure, assertThrows(SQLException.class, () -> DaoUtil.withJoinDeleteObserver(first, (names, count, source) -> {
                assertNull(count);
                inner.addAll(names);
            }, () -> {
                DaoUtil.completedJoinDeletes(first, () -> List.of("inside"), 0, route, failure);
                throw failure;
            })));
            DaoUtil.completedJoinDeletes(first, () -> List.of("after"), 1, route, null);
            return 2;
        });
        DaoUtil.completedJoinDeletes(first, () -> List.of("outside"), 1, route, null);

        assertEquals(2, result);
        assertEquals(List.of("before", "after"), outer);
        assertEquals(List.of("inside"), inner);
    }

    @Test
    public void testPrepareJoinQuery_OnlyCheckedCallersUnwrapPreparationFailure() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class);
        final SQLException cause = new SQLException("prepare failed");
        final DaoUtil.StatementPreparationFailure failure = new DaoUtil.StatementPreparationFailure(cause);
        Mockito.when(dao.prepareQuery("SELECT 1")).thenThrow(failure);

        assertSame(failure, assertThrows(DaoUtil.StatementPreparationFailure.class, () -> DaoUtil.prepareJoinQuery(dao, "SELECT 1", false)));
        assertSame(cause, assertThrows(SQLException.class, () -> DaoUtil.prepareJoinQuery(dao, "SELECT 1", true)));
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
            assertSame(pq, pq.configureForLargeResult());
            verify(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        }
        assertEquals(17, fetchSize[0]);

        fetchSize[0] = Integer.MIN_VALUE;
        Mockito.clearInvocations(stmt);
        try (com.landawn.abacus.jdbc.PreparedQuery pq = JdbcUtil.prepareQuery(conn, "SELECT 1")) {
            pq.configureForLargeResult();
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
    public void testIdExtractionRejectsUnknownPropertiesWhenPreparingAnExtractor() {
        final BeanInfo info = ParserUtil.getBeanInfo(SimpleEntity.class);
        for (final List<String> names : List.of(List.of("missing"), List.of("id", "missing"), Arrays.asList("id", null))) {
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.extractId(new SimpleEntity(), names, info));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.createIdExtractor(names, info));
        }
    }

    @Test
    public void testRefreshProjectionPreservesOrderAndAppendsOnlyMissingIdProperties() {
        final List<String> requested = List.of("name", "tenantId", "age");
        assertEquals(List.of("name", "tenantId", "age", "rowId"), List.copyOf(DaoUtil.getRefreshSelectPropNames(requested, List.of("rowId", "tenantId"))));
        assertSame(requested, DaoUtil.getRefreshSelectPropNames(requested, null));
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

    private static Condition idsToCondition(final Collection<?> ids, final List<String> names, final BeanInfo entityInfo) {
        final DaoUtil.LookupIds lookup = DaoUtil.distinctIds(ids, names, entityInfo);
        return lookup.size() == 0 ? null : lookup.condition(0, lookup.size());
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

        final Condition cond = idsToCondition(List.of(complete, lackingRowId, nullRowId, extraKey), idPropNames, null);
        assertTrue(cond instanceof Or);
        final List<Condition> branches = ((Or) cond).conditions();
        assertEquals(2, branches.size(), "the ids that can match a row, one AND branch each");
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        // Only ids that can match no row: null (the callers skip the batch without a query), nothing is rendered as IS NULL.
        assertNull(idsToCondition(List.of(lackingRowId, nullRowId), idPropNames, null));

        // The documented rejections are kept: an empty batch, a null element, an EntityId with no keys, no declared id property.
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(Arrays.asList(complete, null), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(Seid.of("Row")), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(complete), List.of(), null));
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

        final Condition mapCond = idsToCondition(Arrays.asList(completeMap, null, lackingRowIdMap, nullRowIdMap, extraKeyMap), idPropNames, null);
        assertTrue(mapCond instanceof Or);
        List<Condition> branches = ((Or) mapCond).conditions();
        assertEquals(2, branches.size(), "the ids that can match a row, one AND branch each; the null id is skipped");
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        assertNull(idsToCondition(List.of(lackingRowIdMap, nullRowIdMap), idPropNames, null));

        final RowKey completeKey = new RowKey(1L, 2L);
        final RowKey nullRowIdKey = new RowKey(1L, null);
        final RowKeyRecord nullTenantIdRecord = new RowKeyRecord(null, 2L, "ignored");
        final RowKeyRecord extraPropRecord = new RowKeyRecord(3L, 4L, "ignored");

        final Condition beanCond = idsToCondition(Arrays.asList(completeKey, null, nullRowIdKey, nullTenantIdRecord, extraPropRecord), idPropNames, null);
        assertTrue(beanCond instanceof Or);
        branches = ((Or) beanCond).conditions();
        assertEquals(2, branches.size());
        assertEquals(idPropNames, equalPropNames(branches.get(0)));
        assertEquals(List.of(1L, 2L), branches.get(0).parameters());
        assertEquals(idPropNames, equalPropNames(branches.get(1)));
        assertEquals(List.of(3L, 4L), branches.get(1).parameters());

        assertNull(idsToCondition(List.of(nullRowIdKey, nullTenantIdRecord), idPropNames, null));

        // The documented rejections are kept: an empty batch, every element null, Maps and beans mixed, a bean lacking a
        // declared id property, a non-bean id, no declared id property.
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(), List.of("id"), null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(Arrays.asList(null, null), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(completeKey, completeMap), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(completeMap, completeKey), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(new TenantOnlyKey(1L)), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of("1-2"), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(completeKey), List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(completeMap), List.of(), null));
    }

    @Test
    public void testIdsToCondition_NullIdPropNameListRejectedBeforeSingleIdShortcut() {
        // idPropNameList is validated before the single-id shortcut reads its size: an IAE, not an NPE.
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(1L, 2L), null, null));
        assertThrows(IllegalArgumentException.class, () -> idsToCondition(List.of(mapId("id", 1L)), null, null));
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
                () -> DaoUtil.typedAllEqual(holder, List.of("id", "inner.street"), null));
        assertTrue(failure.getMessage().contains("inner.street"), failure.getMessage());

        final Condition cond = DaoUtil.typedAllEqual(holder, List.of("id"), null);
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

    // A composite lookup produces one AND branch per complete ID.
    private static Condition singleCompositeIdCondition(final Object id, final List<String> idPropNames, final BeanInfo entityInfo) {
        final Condition cond = idsToCondition(Arrays.asList(id), idPropNames, entityInfo);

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

    // distinctIds validates every id BEFORE batchGet/count de-duplicate them. An invalid id (an empty EntityId, a bean
    // whose class lacks a declared id property, a Map among beans) could share its de-duplication key with a valid one and
    // was then dropped silently, so whether it was rejected depended on its position in 'ids'.
    @Test
    public void testDistinctIds_RejectsInvalidIdsRegardlessOfOrder() {
        final List<String> idPropNames = List.of("tenantId", "rowId");
        final RowKey validKey = new RowKey(1L, 2L);
        final RowKeyRecord validRecord = new RowKeyRecord(3L, 4L, "ignored");
        final Map<String, Object> validMap = mapId("tenantId", 1L, "rowId", 2L);
        final EntityId validEntityId = EntityId.of("tenantId", 1L, "rowId", 2L);

        // valid ids pass in any order; null Map/bean elements are skipped and an incomplete id (lacking a declared id
        // property or holding null for one) is not invalid: it matches no row.
        assertDoesNotThrow(() -> DaoUtil.distinctIds(List.of(validKey, validRecord, validKey), idPropNames, null));
        assertDoesNotThrow(() -> DaoUtil.distinctIds(Arrays.asList(null, validRecord, validKey, null), idPropNames, null));
        assertDoesNotThrow(() -> DaoUtil.distinctIds(List.of(new RowKey(1L, null), new RowKeyRecord(null, 4L, "x")), idPropNames, null));
        assertDoesNotThrow(() -> DaoUtil.distinctIds(Arrays.asList(null, validMap, mapId("tenantId", 1L), mapId()), idPropNames, null));
        assertDoesNotThrow(() -> DaoUtil.distinctIds(List.of(validEntityId, EntityId.of("tenantId", 1L)), idPropNames, null));

        // a bean whose class lacks a declared id property is rejected after a valid id of another class, as it is alone
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(new TenantOnlyKey(1L)), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validKey, new TenantOnlyKey(1L)), idPropNames, null));
        assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.distinctIds(Arrays.asList(validRecord, null, validKey, new TenantOnlyKey(1L)), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validKey, "1-2"), idPropNames, null));

        // a Map after a valid bean, a bean after a valid Map
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validKey, validMap), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validRecord, validKey, validMap), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validMap, validKey), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(null, validMap, validRecord), idPropNames, null));

        // an empty or null EntityId is rejected whatever its position
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validEntityId, Seid.of("Row")), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(Seid.of("Row"), validEntityId), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(validEntityId, null), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(null, validEntityId), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validEntityId, validKey), idPropNames, null));

        // all-null Map/bean ids, no ids, no id property names
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(null, null), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(), idPropNames, null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validKey), List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(validEntityId), null, null));
    }

    @Test
    public void testDistinctIdsRejectsMixedCompositeIdsInEitherOrder() {
        final List<String> idPropNames = List.of("tenantId", "rowId");
        final EntityId entityId = EntityId.of("tenantId", 1L, "rowId", 2L);
        final RowKey bean = new RowKey(3L, 4L);
        final RowKeyRecord record = new RowKeyRecord(5L, 6L, "ignored");
        final Map<String, Object> map = mapId("tenantId", 7L, "rowId", 8L);

        for (final Object other : List.of(bean, record, map)) {
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(entityId, other), idPropNames, null));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(null, entityId, other), idPropNames, null));
            assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(List.of(other, entityId), idPropNames, null));
        }

        // The messages identify the invalid element of 'ids'.
        final IllegalArgumentException nullId = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.distinctIds(Arrays.asList(entityId, null), idPropNames, null));
        assertTrue(nullId.getMessage().contains("'id'"), nullId.getMessage());
        assertFalse(nullId.getMessage().contains("entityId"), nullId.getMessage());

        final IllegalArgumentException emptyId = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.distinctIds(List.of(entityId, Seid.of("Row")), idPropNames, null));
        assertTrue(emptyId.getMessage().contains("'ids'"), emptyId.getMessage());
        assertFalse(emptyId.getMessage().contains("'entityId'"), emptyId.getMessage());

        final IllegalArgumentException mixed = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.distinctIds(List.of(entityId, bean), idPropNames, null));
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

    @Test
    public void testUncheckedComplete_DrainsAllFuturesBeforeThrowing() throws InterruptedException, ExecutionException {
        assertFuturesDrained(true);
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

    @Test
    public void testComplete_CollectingFailuresRetainsSuccessfulUpdateCounts() {
        final SQLException loadFailure = new SQLException("load failed");
        final SQLException updateFailure = new SQLException("update failed");
        final List<Exception> failures = new ArrayList<>();
        final ContinuableFuture<Void> load = ContinuableFuture.run(() -> {
            throw loadFailure;
        }, Runnable::run);
        final ContinuableFuture<Integer> update = ContinuableFuture.call(() -> {
            throw updateFailure;
        }, Runnable::run);

        DaoUtil.complete(List.of(load), null, failures::add);
        final int sum = DaoUtil.completeSum(List.of(ContinuableFuture.completed(2), update, ContinuableFuture.completed(3)), null, failures::add);

        assertEquals(5, sum);
        assertEquals(List.of(loadFailure, updateFailure), failures);
    }

    @Test
    public void testComplete_DrainsAllFuturesBeforeThrowing() throws InterruptedException, ExecutionException {
        assertFuturesDrained(false);
    }

    @SuppressWarnings("unchecked")
    private static void assertFuturesDrained(final boolean unchecked) throws InterruptedException, ExecutionException {
        final Future<Void> failed = Mockito.mock(Future.class);
        final Future<Void> second = Mockito.mock(Future.class);
        final SQLException sql = new SQLException("first");
        final ExecutionException carrier = new ExecutionException(sql);
        final IllegalStateException cleanup = new IllegalStateException("cleanup");
        carrier.addSuppressed(cleanup);
        Mockito.when(failed.get()).thenThrow(carrier);

        // Use a real ContinuableFuture. Its getAsResult() strips the carrier's suppressed failures.
        final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.wrap(failed), ContinuableFuture.wrap(second));
        if (unchecked) {
            assertSame(sql, assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(futures)).getCause());
        } else {
            assertSame(sql, assertThrows(SQLException.class, () -> DaoUtil.complete(futures)));
        }

        verify(second).get();
        assertEquals(List.of(cleanup), Arrays.asList(sql.getSuppressed()));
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

    // The tasks run on other threads: an InterruptedException one of them failed with, wrapped or suppressed on an earlier
    // failure, says nothing about the calling thread.
    @Test
    public void testCompletionOfAnInterruptedTaskLeavesTheCallersInterruptStatusAlone() {
        try {
            for (int variant = 0; variant < 2; variant++) {
                final int v = variant;
                final InterruptedException interrupted = new InterruptedException("task interrupted");
                final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                    throw interrupted;
                }, Runnable::run));

                final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class, () -> {
                    if (v == 0) {
                        DaoUtil.complete(runs);
                    } else {
                        DaoUtil.uncheckedComplete(runs);
                    }
                });

                assertSame(interrupted, thrown.getCause());
                assertFalse(Thread.interrupted(), "variant " + v);

                // Suppressed on the failure of a task awaited before it.
                final SQLException first = new SQLException("first task");
                final InterruptedException laterInterrupted = new InterruptedException("second task interrupted");
                final List<ContinuableFuture<Void>> twoRuns = List.of(ContinuableFuture.run(() -> {
                    throw first;
                }, Runnable::run), ContinuableFuture.run(() -> {
                    throw laterInterrupted;
                }, Runnable::run));

                final Exception primary = assertThrows(Exception.class, () -> {
                    if (v == 0) {
                        DaoUtil.complete(twoRuns);
                    } else {
                        DaoUtil.uncheckedComplete(twoRuns);
                    }
                });

                assertSame(first, v == 0 ? primary : primary.getCause());
                assertTrue(Arrays.asList(first.getSuppressed()).contains(laterInterrupted), Arrays.toString(first.getSuppressed()));
                assertFalse(Thread.interrupted(), "variant " + v);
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
    public void completionExceptionKeepsTaskErrorPrimaryAndPreservesWrapperFailures() {
        for (final boolean unchecked : List.of(false, true)) {
            final SQLException sqlFailure = new SQLException("first task");
            final AssertionError error = new AssertionError("second task");
            final Exception cleanup = new IllegalStateException("cleanup");
            final CompletionException wrapper = new CompletionException(new java.lang.reflect.InvocationTargetException(error));
            wrapper.addSuppressed(cleanup);
            final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
                throw sqlFailure;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw wrapper;
            }, Runnable::run));

            assertSame(error, assertThrows(AssertionError.class, () -> {
                if (unchecked) {
                    DaoUtil.uncheckedComplete(futures);
                } else {
                    DaoUtil.complete(futures);
                }
            }));
            assertEquals(List.of(cleanup, sqlFailure), Arrays.asList(error.getSuppressed()));
        }
    }

    @Test
    public void completionExceptionExposesNestedSqlAndPreservesExistingUncheckedTranslation() {
        final SQLException sqlFailure = new SQLException("worker");
        final UncheckedSQLException unchecked = new UncheckedSQLException(sqlFailure);
        final CompletionException wrapper = new CompletionException(new java.lang.reflect.UndeclaredThrowableException(unchecked));
        final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
            throw wrapper;
        }, Runnable::run));

        assertSame(sqlFailure, assertThrows(SQLException.class, () -> DaoUtil.complete(futures)));
        assertSame(unchecked, assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(futures)));
    }

    @Test
    public void duplicateCarriersOfOneFailureDoNotCreateCircularSuppression() {
        final AssertionError error = new AssertionError("shared failure");
        final IllegalStateException cleanup = new IllegalStateException("cleanup");
        final java.lang.reflect.InvocationTargetException second = new java.lang.reflect.InvocationTargetException(error);
        second.addSuppressed(cleanup);
        final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
            throw error;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw second;
        }, Runnable::run));

        assertSame(error, assertThrows(AssertionError.class, () -> DaoUtil.complete(futures)));
        assertEquals(List.of(cleanup), Arrays.asList(error.getSuppressed()));
        assertSame(error, DaoUtil.collectSubmittedTaskFailure(error, second));
        assertEquals(List.of(cleanup), Arrays.asList(error.getSuppressed()));
    }

    @Test
    public void completingTheSameFailedFuturesTwiceDoesNotAccumulateErrorCarriers() {
        final LinkageError first = new LinkageError("first");
        final AssertionError later = new AssertionError("later");
        final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
            throw first;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw later;
        }, Runnable::run));
        assertSame(first, assertThrows(LinkageError.class, () -> DaoUtil.complete(futures)));
        assertSame(first, assertThrows(LinkageError.class, () -> DaoUtil.uncheckedComplete(futures)));
        assertEquals(1, first.getSuppressed().length);
        assertSame(later, taskFailureOf(first.getSuppressed()[0]));
    }

    @Test
    public void repeatedSecondaryFailuresRetainOneReportAndAnyAdditionalCleanup() {
        final SQLException primary = new SQLException("first");
        final SQLException later = new SQLException("second");
        final IllegalStateException cleanup = new IllegalStateException("cleanup");
        final CompletionException wrapper = new CompletionException(later);
        wrapper.addSuppressed(cleanup);
        final ContinuableFuture<Void> first = ContinuableFuture.run(() -> {
            throw primary;
        }, Runnable::run);
        final ContinuableFuture<Void> second = ContinuableFuture.run(() -> {
            throw later;
        }, Runnable::run);
        final List<ContinuableFuture<Void>> futures = List.of(first, second, second, ContinuableFuture.run(() -> {
            throw wrapper;
        }, Runnable::run));

        assertSame(primary, assertThrows(SQLException.class, () -> DaoUtil.complete(futures)));
        assertSame(primary, assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedComplete(futures)).getCause());
        assertEquals(List.of(later), Arrays.asList(primary.getSuppressed()));
        assertEquals(List.of(cleanup), Arrays.asList(later.getSuppressed()));

        final IllegalStateException rejected = new IllegalStateException("submission");
        assertSame(rejected, DaoUtil.collectSubmittedTaskFailure(rejected, later));
        assertSame(rejected, DaoUtil.collectSubmittedTaskFailure(rejected, later));
        assertEquals(List.of(later), Arrays.asList(rejected.getSuppressed()));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void nullFutureDoesNotLeaveLaterTasksRunning() throws InterruptedException, ExecutionException {
        final Future<Void> later = Mockito.mock(Future.class);
        final List<ContinuableFuture<Void>> futures = Arrays.asList(null, ContinuableFuture.wrap(later));

        assertThrows(NullPointerException.class, () -> DaoUtil.complete(futures));
        verify(later).get();
    }

    @Test
    public void repeatedSqlFailureKeepsCleanupWithoutSuppressingItsOwnCarrier() {
        for (final boolean direct : List.of(true, false)) {
            final SQLException sql = new SQLException("connection unavailable");
            final Exception first = direct ? sql : new RuntimeException(sql);
            final Exception second = direct ? new UncheckedSQLException(sql) : new RuntimeException(sql);
            final IllegalStateException cleanup = new IllegalStateException("cleanup");
            second.addSuppressed(cleanup);

            final List<ContinuableFuture<Void>> futures = List.of(ContinuableFuture.run(() -> {
                throw first;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw second;
            }, Runnable::run));

            assertSame(sql, assertThrows(SQLException.class, () -> DaoUtil.complete(futures)));
            assertEquals(List.of(cleanup), Arrays.asList(sql.getSuppressed()));
        }
    }

    @Test
    public void rejectionDoesNotSuppressAWrappedSqlFailureOnItsOwnCause() {
        final SQLException sql = new SQLException("connection unavailable");
        final UncheckedSQLException task = new UncheckedSQLException(sql);
        final IllegalStateException cleanup = new IllegalStateException("task cleanup");
        task.addSuppressed(cleanup);

        assertSame(sql, DaoUtil.collectSubmittedTaskFailure(sql, new ExecutionException(task)));
        assertSame(sql, DaoUtil.collectSubmittedTaskFailure(sql, new CompletionException(task)));
        assertEquals(List.of(cleanup), Arrays.asList(sql.getSuppressed()));
    }

    @Test
    public void repeatedSqlFailuresAfterRejectionRetainEachCleanupOnlyOnce() {
        final IllegalStateException rejected = new IllegalStateException("submission");
        final SQLException sql = new SQLException("connection unavailable");
        final UncheckedSQLException task = new UncheckedSQLException(sql);
        final IllegalStateException first = new IllegalStateException("task cleanup");
        final IllegalStateException second = new IllegalStateException("carrier cleanup");
        task.addSuppressed(first);
        final CompletionException carrier = new CompletionException(task);
        carrier.addSuppressed(second);

        assertSame(rejected, DaoUtil.collectSubmittedTaskFailure(rejected, sql));
        assertSame(rejected, DaoUtil.collectSubmittedTaskFailure(rejected, task));
        assertSame(rejected, DaoUtil.collectSubmittedTaskFailure(rejected, new ExecutionException(carrier)));
        assertEquals(List.of(sql), Arrays.asList(rejected.getSuppressed()));
        assertEquals(List.of(first, second), Arrays.asList(sql.getSuppressed()));
    }

    @Test
    public void failureOfSubmissionAndTaskCanCarryTheSameError() {
        final AssertionError error = new AssertionError("task");
        final CompletionException submission = new CompletionException(error);
        final IllegalStateException cleanup = new IllegalStateException("submission cleanup");
        submission.addSuppressed(cleanup);
        final ExecutionException task = new ExecutionException(error);
        final SQLException close = new SQLException("task cleanup");
        task.addSuppressed(close);

        assertSame(error, DaoUtil.collectSubmittedTaskFailure(submission, error));
        assertSame(error, DaoUtil.collectSubmittedTaskFailure(submission, task));
        assertSame(error, DaoUtil.collectSubmittedTaskFailure(submission, submission));
        assertEquals(List.of(cleanup, close), Arrays.asList(error.getSuppressed()));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void interruptedCallerReadsAnAlreadyFailedTaskOnlyOnce() throws InterruptedException, ExecutionException {
        final Future<Void> failed = Mockito.mock(Future.class);
        final InterruptedException worker = new InterruptedException("worker");
        Mockito.when(failed.get()).thenThrow(new ExecutionException(worker));
        final ContinuableFuture<Void> future = ContinuableFuture.wrap(failed);
        Thread.currentThread().interrupt();
        try {
            assertSame(worker, assertThrows(UncheckedInterruptedException.class, () -> DaoUtil.complete(List.of(future))).getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(failed).get();
    }

    @Test
    void aSuppressedUncheckedInterruptionOfATaskDoesNotInterruptTheCaller() {
        final SQLException first = new SQLException("first");
        final UncheckedInterruptedException later = new UncheckedInterruptedException(new InterruptedException("later"));
        final List<ContinuableFuture<Void>> tasks = List.of(ContinuableFuture.run(() -> {
            throw first;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw later;
        }, Runnable::run));
        try {
            assertSame(first, assertThrows(SQLException.class, () -> DaoUtil.complete(tasks)));
            assertEquals(List.of(later), Arrays.asList(first.getSuppressed()));
            assertFalse(Thread.interrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void workerInterruptionWrappedByACompletionStageDoesNotInterruptTheCaller() {
        final InterruptedException interrupted = new InterruptedException("worker");
        final CompletionException completion = new CompletionException(interrupted);
        try {
            final UncheckedInterruptedException converted = assertThrows(UncheckedInterruptedException.class, () -> DaoUtil.uncheckedSql(() -> {
                throw completion;
            }));
            assertSame(interrupted, converted.getCause());
            assertFalse(Thread.currentThread().isInterrupted());

            final ContinuableFuture<Void> task = ContinuableFuture.run(() -> {
                throw completion;
            }, Runnable::run);
            assertThrows(UncheckedInterruptedException.class, () -> DaoUtil.complete(List.of(task)));
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void completeSumChecksOnlyTheFinalTotalAfterAllTasksHaveCompleted() throws SQLException {
        final List<ContinuableFuture<Integer>> counts = List.of(ContinuableFuture.completed(Integer.MAX_VALUE), ContinuableFuture.completed(2),
                ContinuableFuture.completed(-3));
        assertEquals(Integer.MAX_VALUE - 1, DaoUtil.completeSum(counts));
        assertEquals(Integer.MAX_VALUE - 1, DaoUtil.uncheckedCompleteSum(counts));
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

    interface OnlyCrudJoinHelper extends CrudJoinEntityHelper<Object, Long, TestCrudJoinDao> {
    }

    @Test
    public void testGetCrudDao_NotCrudDao_Throws() {
        final OnlyCrudJoinHelper helper = Mockito.mock(OnlyCrudJoinHelper.class);
        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getCrudReadOps(helper));
    }

    interface OnlyUncheckedCrudJoinHelper extends UncheckedCrudJoinEntityHelper<Object, Long, TestUncheckedCrudJoinDao> {
    }

    @Test
    public void testGetCrudDao_NotUncheckedCrudDao_Throws() {
        final OnlyUncheckedCrudJoinHelper helper = Mockito.mock(OnlyUncheckedCrudJoinHelper.class);
        assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getCrudReadOps(helper));
    }

    @Test
    public void testUncheckedCompleteSum_FailureWraps() {
        final ContinuableFuture<Integer> failed = ContinuableFuture.call(() -> {
            throw new SQLException("boom");
        });
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedCompleteSum(List.of(failed)));
    }

    @Test
    public void testCompleteSum_FailureWraps() {
        final ContinuableFuture<Integer> failed = ContinuableFuture.call(() -> {
            throw new SQLException("boom");
        });
        assertThrows(SQLException.class, () -> DaoUtil.completeSum(List.of(failed)));
    }

    @Test
    public void testThrowUncheckedSQLException_DirectSQLException() {
        final SQLException sql = new SQLException("direct");
        assertThrows(UncheckedSQLException.class, () -> DaoUtil.throwUncheckedSQLException.accept(sql));
    }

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

    @lombok.Data
    public static class CompParent {
        @com.landawn.abacus.annotation.Id
        private Long id;
        private String tenant;
        private String code;

        @com.landawn.abacus.annotation.JoinedBy({ "tenant", "code=parentCode" })
        private List<CompChild> children;
    }

    public record CompChild(String tenant, String parentCode) {
    }

    interface CompParentDao extends Dao<CompParent, CompParentDao>, JoinEntityHelper<CompParent, CompParentDao> {
    }

    @Test
    void sourceSelectionAddsEachCompositeJoinKeyOnlyOnce() {
        final CompParentDao dao = Mockito.mock(CompParentDao.class);
        Mockito.doReturn(CompParentDao.class).when(dao).targetDaoInterface();
        Mockito.when(dao.targetEntityClass()).thenReturn(CompParent.class);
        Mockito.when(dao.targetTableName()).thenReturn("comp_parent");
        final List<String> selected = List.of("id");
        final List<String> keys = List.of("id", "tenant", "code");

        assertEquals(keys, DaoUtil.includeSourceJoinPropNames(dao, selected, CompChild.class));
        assertEquals(keys, DaoUtil.includeSourceJoinPropNames(dao, selected, List.of(CompChild.class, CompChild.class)));
        assertEquals(keys, DaoUtil.includeAllSourceJoinPropNames(dao, selected));
        assertEquals(List.of("id", "TENANT", "code"), DaoUtil.includeSourceJoinPropNames(dao, List.of("id", "TENANT"), CompChild.class));
        assertSame(keys, DaoUtil.includeAllSourceJoinPropNames(dao, keys));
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

    // ==================== Distinct Snapshot ====================

    @Nested
    class DistinctSnapshotTests {

        @Test
        void keepsEncounterOrderAndNullElementsOfALargeSelection() {
            final List<String> names = new ArrayList<>(Arrays.asList("j", "i", "h", null, "g", "f", "e", "d", "c", "b", "a", "j", null));
            final Collection<String> snapshot = DaoUtil.distinctSnapshot(names);
            names.clear();

            assertEquals(Arrays.asList("j", "i", "h", null, "g", "f", "e", "d", "c", "b", "a"), new ArrayList<>(snapshot));
            assertTrue(snapshot.contains(null));
            assertTrue(snapshot.contains("a"));
            assertFalse(snapshot.contains("z"));
            assertSame(snapshot, DaoUtil.distinctSnapshot(snapshot));
        }

        @Test
        void snapshotCannotBeModified() {
            for (final Collection<String> source : List.<Collection<String>> of(List.of("a", "b"), List.of("a"), Set.of("a", "b", "c"))) {
                final Collection<String> snapshot = DaoUtil.distinctSnapshot(source);
                final Iterator<String> it = snapshot.iterator();
                it.next();

                assertThrows(UnsupportedOperationException.class, it::remove);
                assertThrows(UnsupportedOperationException.class, () -> snapshot.add("x"));
                assertThrows(UnsupportedOperationException.class, snapshot::clear);
                assertEquals(source.size(), snapshot.size());
            }
        }
    }

    // ==================== Application List Override Detection ====================

    @Nested
    class ListOverrideDetectionTests {

        private boolean overrides(final Class<?>... interfaces) {
            final Object proxy = Proxy.newProxyInstance(DaoUtilTest.class.getClassLoader(), interfaces, (target, method, args) -> null);
            return DaoUtil.hasApplicationListOverride(proxy);
        }

        @Test
        void onlyAnEffectiveDefaultOrQueryDeclarationIsAnOverride() {
            assertEquals(false, overrides(PlainListOverrideDao.class));
            assertEquals(false, overrides(PlainUncheckedListOverrideDao.class));
            assertEquals(false, overrides(PlainReadOnlyListOverrideDao.class));
            assertEquals(false, overrides(RedeclaringListOverrideDao.class));
            assertEquals(false, overrides(OtherOverloadListOverrideDao.class));
            assertEquals(false, overrides(RestoringListOverrideDao.class));

            assertEquals(true, overrides(QueryListOverrideDao.class));
            assertEquals(true, overrides(InheritingListOverrideDao.class));
            assertEquals(true, overrides(Runnable.class, InheritingListOverrideDao.class));
            assertEquals(true, overrides(MixedOverrideDao.class));
        }

        @Test
        void detectsMixinQueryOverrideOnMock() {
            final MixedOverrideDao dao = mock(MixedOverrideDao.class);
            assertTrue(DaoUtil.hasApplicationListOverride(dao));
        }
    }

    interface CustomListMixin<T> {
        @Query("SELECT id FROM row_table")
        List<T> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface MixedOverrideDao extends CrudDao<ListOverrideRow, Long, MixedOverrideDao>, CustomListMixin<ListOverrideRow> {
    }

    public static class ListOverrideRow {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    interface PlainListOverrideDao extends CrudDao<ListOverrideRow, Long, PlainListOverrideDao> {
    }

    interface PlainUncheckedListOverrideDao extends UncheckedCrudDao<ListOverrideRow, Long, PlainUncheckedListOverrideDao> {
    }

    interface PlainReadOnlyListOverrideDao extends ReadOnlyCrudDao<ListOverrideRow, Long, PlainReadOnlyListOverrideDao> {
    }

    interface RedeclaringListOverrideDao extends CrudDao<ListOverrideRow, Long, RedeclaringListOverrideDao> {
        @Override
        List<ListOverrideRow> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface QueryListOverrideDao extends CrudDao<ListOverrideRow, Long, QueryListOverrideDao> {
        @Override
        @Query("SELECT id FROM row_table")
        List<ListOverrideRow> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface DefaultListOverrideBase<TD extends DefaultListOverrideBase<TD>> extends CrudDao<ListOverrideRow, Long, TD> {
        @Override
        default List<ListOverrideRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return List.of();
        }
    }

    interface InheritingListOverrideDao extends DefaultListOverrideBase<InheritingListOverrideDao> {
    }

    interface RestoringListOverrideDao extends DefaultListOverrideBase<RestoringListOverrideDao> {
        @Override
        List<ListOverrideRow> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface OtherOverloadListOverrideDao extends CrudDao<ListOverrideRow, Long, OtherOverloadListOverrideDao> {
        @Override
        default <R> List<R> list(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) throws SQLException {
            return List.of();
        }
    }

    // ==================== Carrier Unwrapping & Suppressed Transfer ====================

    @Nested
    class WrapperSuppressedTransferTests {
        private static final int COMPLETE = 0;
        private static final int UNCHECKED_COMPLETE = 1;
        private static final int COMPLETE_SUM = 2;
        private static final int UNCHECKED_COMPLETE_SUM = 3;

        private InvocationTargetException wrapped(final Throwable failure, final Throwable intermediate) {
            final UndeclaredThrowableException ute = new UndeclaredThrowableException(failure);
            ute.addSuppressed(intermediate);
            return new InvocationTargetException(ute);
        }

        private Executable completion(final int variant, final Exception taskFailure, final Exception laterFailure) {
            final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
                throw taskFailure;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw laterFailure;
            }, Runnable::run));
            final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
                throw taskFailure;
            }, Runnable::run), ContinuableFuture.call(() -> {
                throw laterFailure;
            }, Runnable::run));

            return () -> {
                switch (variant) {
                    case COMPLETE -> DaoUtil.complete(runs);
                    case UNCHECKED_COMPLETE -> DaoUtil.uncheckedComplete(runs);
                    case COMPLETE_SUM -> DaoUtil.completeSum(calls);
                    default -> DaoUtil.uncheckedCompleteSum(calls);
                }
            };
        }

        private void assertSuppressed(final Throwable thrown, final Throwable... expected) {
            final List<Throwable> suppressed = Arrays.asList(thrown.getSuppressed());

            for (final Throwable e : expected) {
                assertTrue(suppressed.stream().filter(s -> s == e).count() == 1, () -> "expected once: " + e + " in " + suppressed);
            }

            assertFalse(suppressed.contains(thrown), "no self-suppression");
        }

        @Test
        void workerFailureTranslationRetainsTheOriginalSqlFailureAndWrapperDiagnostics() {
            final SQLException sql = new SQLException("worker query");
            final IOException cleanup = new IOException("cleanup");
            final InvocationTargetException carrier = wrapped(sql, cleanup);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.throwUncheckedSQLException.accept(carrier));
            assertSame(sql, thrown.getCause());
            assertSuppressed(thrown, cleanup);
        }

        @Test
        void carrierWithoutACauseRemainsTheReportedFailure() {
            final InvocationTargetException carrier = new InvocationTargetException(null);
            assertSame(carrier, DaoUtil.unwrapCarrier(carrier));
        }

        @Test
        void unwrappingStopsAtSelfReferencesAndCycles() {
            final InvocationTargetException first = mock(InvocationTargetException.class);
            final InvocationTargetException second = mock(InvocationTargetException.class);
            when(first.getCause()).thenReturn(first);
            assertSame(first, DaoUtil.unwrapCarrier(first));

            when(first.getCause()).thenReturn(second);
            when(second.getCause()).thenReturn(first);
            final Throwable result = DaoUtil.unwrapCarrier(first);
            assertTrue(result == first || result == second);
        }

        @Test
        void submittedTaskErrorCannotDisplaceAWrappedVmError() {
            final var vm = new OutOfMemoryError("simulated");
            final var carrier = new CompletionException(vm);
            final var later = new AssertionError("later");
            assertSame(carrier, DaoUtil.collectSubmittedTaskFailure(carrier, later));
            assertSuppressed(carrier, later);
        }

        @Test
        void promotionIndexesFailuresAlreadySuppressedByTheNewCarrier() {
            final var error = new AssertionError("task error");
            final var extra = new SQLException("cleanup");
            final var promoted = new CompletionException(error);
            promoted.addSuppressed(extra);
            final List<ContinuableFuture<Void>> tasks = new ArrayList<>();
            for (final Exception failure : List.of(new SQLException("one"), new SQLException("two"), promoted, new CompletionException(extra))) {
                tasks.add(ContinuableFuture.run(() -> {
                    throw failure;
                }, Runnable::run));
            }
            assertSame(error, assertThrows(AssertionError.class, () -> DaoUtil.complete(tasks)));
            assertSuppressed(error, extra);
            assertTrue(Arrays.stream(error.getSuppressed()).noneMatch(e -> e.getCause() == extra));
        }

        @Test
        void twoPromotionsDoNotReportTheFirstTaskTwice() {
            final var first = new SQLException("first");
            final var second = new AssertionError("second");
            final var third = new StackOverflowError("third");
            final List<ContinuableFuture<Void>> tasks = new ArrayList<>();
            for (final Throwable error : List.of(first, second, third, first)) {
                tasks.add(ContinuableFuture.run(() -> {
                    throw new CompletionException(error);
                }, Runnable::run));
            }
            assertSame(third, assertThrows(StackOverflowError.class, () -> DaoUtil.complete(tasks)));
            assertSuppressed(third, second);
            assertEquals(1, second.getSuppressed().length);
            assertSame(first, second.getSuppressed()[0].getCause());
            assertTrue(Arrays.stream(third.getSuppressed()).noneMatch(e -> e == first || e.getCause() == first));
        }

        @Test
        void sqlFailureInsideNestedWrappers_checkedCompletion_keepsTheIntermediateSuppressedFailure() {
            for (final int variant : new int[] { COMPLETE, COMPLETE_SUM }) {
                final SQLException sqlEx = new SQLException("task");
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final SQLException thrown = assertThrows(SQLException.class, completion(variant, wrapped(sqlEx, intermediate), later));

                assertSame(sqlEx, thrown, "variant " + variant);
                assertSuppressed(thrown, intermediate, later);
            }
        }

        @Test
        void sqlFailureInsideNestedWrappers_uncheckedCompletion_keepsTheIntermediateSuppressedFailure() {
            for (final int variant : new int[] { UNCHECKED_COMPLETE, UNCHECKED_COMPLETE_SUM }) {
                final SQLException sqlEx = new SQLException("task");
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, completion(variant, wrapped(sqlEx, intermediate), later));

                assertSame(sqlEx, thrown.getCause(), "variant " + variant);
                assertSuppressed(sqlEx, intermediate, later);
            }
        }

        @Test
        void sqlCauseOfInnermostException_keepsSuppressedFailuresOfEveryDroppedException() {
            for (int variant = 0; variant < 4; variant++) {
                final SQLException sqlEx = new SQLException("task");
                final IllegalStateException carrier = new IllegalStateException("carrier", sqlEx);
                final IOException onCarrier = new IOException("on carrier");
                carrier.addSuppressed(onCarrier);
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final Throwable thrown = assertThrows(Exception.class, completion(variant, wrapped(carrier, intermediate), later));
                final Throwable sql = thrown instanceof UncheckedSQLException ? thrown.getCause() : thrown;

                assertSame(sqlEx, sql, "variant " + variant);
                assertSuppressed(sqlEx, intermediate, onCarrier, later);
            }
        }

        @Test
        void errorInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
            for (int variant = 0; variant < 4; variant++) {
                final LinkageError error = new LinkageError("task");
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final LinkageError thrown = assertThrows(LinkageError.class, completion(variant, wrapped(error, intermediate), later));

                assertSame(error, thrown, "variant " + variant);
                assertSuppressed(thrown, intermediate, later);
            }
        }

        @Test
        void runtimeFailureInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
            for (int variant = 0; variant < 4; variant++) {
                final IllegalStateException failure = new IllegalStateException("task");
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final IllegalStateException thrown = assertThrows(IllegalStateException.class, completion(variant, wrapped(failure, intermediate), later));

                assertSame(failure, thrown, "variant " + variant);
                assertSuppressed(thrown, intermediate, later);
            }
        }

        @Test
        void checkedNonSqlFailureInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
            for (int variant = 0; variant < 4; variant++) {
                final IOException failure = new IOException("task");
                final IOException intermediate = new IOException("cleanup of the task");
                final SQLException later = new SQLException("later task");

                final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, completion(variant, wrapped(failure, intermediate), later));

                assertSame(failure, thrown.getCause(), "variant " + variant);
                assertSuppressed(thrown, intermediate, later);
            }
        }

        @Test
        void consumers_addEachFailureOnceAndNeverTheTargetItself() {
            final SQLException sqlEx = new SQLException("task");
            final IOException shared = new IOException("shared");
            final IOException onTarget = new IOException("already on the target");
            sqlEx.addSuppressed(onTarget);
            final UndeclaredThrowableException ute = new UndeclaredThrowableException(sqlEx);
            ute.addSuppressed(shared);
            ute.addSuppressed(onTarget);
            ute.addSuppressed(sqlEx);
            final InvocationTargetException ite = new InvocationTargetException(ute);
            ite.addSuppressed(shared);

            final SQLException thrown = assertThrows(SQLException.class, () -> DaoUtil.throwSQLExceptionAction.accept(ite));

            assertSame(sqlEx, thrown);
            assertEquals(List.of(onTarget, shared), Arrays.asList(thrown.getSuppressed()));

            final SQLException sqlEx2 = new SQLException("task 2");
            final IOException intermediate = new IOException("intermediate");
            final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                    () -> DaoUtil.throwUncheckedSQLException.accept(wrapped(sqlEx2, intermediate)));

            assertSame(sqlEx2, uncheckedThrown.getCause());
            assertEquals(List.of(intermediate), Arrays.asList(sqlEx2.getSuppressed()));
        }

        @Test
        void uncheckedSql_keepsTheIntermediateSuppressedFailure() {
            final SQLException sqlEx = new SQLException("prepare");
            final IOException intermediate = new IOException("intermediate");
            final InvocationTargetException ite = new InvocationTargetException(sqlEx);
            ite.addSuppressed(intermediate);
            final UndeclaredThrowableException failure = new UndeclaredThrowableException(ite);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedSql(() -> {
                throw failure;
            }));

            assertSame(sqlEx, thrown.getCause());
            assertEquals(List.of(intermediate), Arrays.asList(sqlEx.getSuppressed()));
        }

        @Test
        void uncheckedSql_rethrowsAnErrorCarryingAnSqlExceptionAsItself() {
            final SQLException sqlEx = new SQLException("prepare");
            final AssertionError error = new AssertionError("x", sqlEx);
            final IOException onUte = new IOException("on the UndeclaredThrowableException");
            final IOException onIte = new IOException("on the InvocationTargetException");
            final UndeclaredThrowableException ute = new UndeclaredThrowableException(error);
            ute.addSuppressed(onUte);
            final InvocationTargetException ite = new InvocationTargetException(ute);
            ite.addSuppressed(onIte);

            final AssertionError thrown = assertThrows(AssertionError.class, () -> DaoUtil.uncheckedSql(() -> {
                throw new UndeclaredThrowableException(error);
            }));

            assertSame(error, thrown);
            assertSame(sqlEx, thrown.getCause());

            final AssertionError thrownThroughWrappers = assertThrows(AssertionError.class, () -> DaoUtil.uncheckedSql(() -> {
                throw new UndeclaredThrowableException(ite);
            }));

            assertSame(error, thrownThroughWrappers);
            assertSuppressed(thrownThroughWrappers, onUte, onIte);
        }

        @Test
        void taskFailures_indexesUnwrappedPrimarySuppressedAndPromotionUnwrappedSuppressed() {
            // Case A: primary wrapper's unwrapped failure already suppresses dup; later task reports wrapped dup with cleanup failure.
            final SQLException first = new SQLException("first");
            final SQLException dup = new SQLException("dup");
            first.addSuppressed(dup);
            final IOException dupWrapperCleanup = new IOException("dup-wrapper-cleanup");
            final CompletionException dupCarrier = new CompletionException(dup);
            dupCarrier.addSuppressed(dupWrapperCleanup);

            final List<ContinuableFuture<Void>> caseA = List.of(ContinuableFuture.run(() -> {
                throw new CompletionException(first);
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw dupCarrier;
            }, Runnable::run));

            final SQLException thrownA = assertThrows(SQLException.class, () -> DaoUtil.complete(caseA));
            assertSame(first, thrownA);
            assertEquals(1, first.getSuppressed().length, "dup must not be added a second time under its wrapper");
            assertSame(dup, first.getSuppressed()[0]);
            assertTrue(Arrays.asList(dup.getSuppressed()).contains(dupWrapperCleanup), "cleanup failure on wrapper must transfer to dup");

            // Case B: outranks(next, first) where next (Error inside CompletionException) already suppresses first under another wrapper.
            final SQLException firstB = new SQLException("first-b");
            final IOException primaryCleanup = new IOException("primary-wrapper-cleanup");
            final CompletionException primaryWrapper = new CompletionException(firstB);
            primaryWrapper.addSuppressed(primaryCleanup);

            final AssertionError err = new AssertionError("promoted-error");
            final CompletionException existingFirstWrapper = new CompletionException(firstB);
            err.addSuppressed(existingFirstWrapper);

            final List<ContinuableFuture<Void>> caseB = List.of(ContinuableFuture.run(() -> {
                throw primaryWrapper;
            }, Runnable::run), ContinuableFuture.run(() -> {
                throw new CompletionException(err);
            }, Runnable::run));

            final AssertionError thrownB = assertThrows(AssertionError.class, () -> DaoUtil.complete(caseB));
            assertSame(err, thrownB);
            assertEquals(1, err.getSuppressed().length, "primary wrapper of already-suppressed firstB must not be duplicated");
            assertSame(existingFirstWrapper, err.getSuppressed()[0]);
            assertTrue(Arrays.asList(firstB.getSuppressed()).contains(primaryCleanup), "cleanup failure on discarded primary wrapper must transfer to firstB");
        }

        @Test
        void collectSubmittedTaskFailure_deduplicatesWrappedSuppressedAndTransfersCleanup() {
            // Primary wrapper's unwrapped cause already suppresses dupSql;
            // a later wrapped duplicate carrying a cleanup failure must transfer cleanup onto dupSql without duplicating.
            final SQLException primarySql = new SQLException("primary-sql");
            final SQLException dupSql = new SQLException("dup-sql");
            primarySql.addSuppressed(dupSql);
            final CompletionException primaryWrapper = new CompletionException(primarySql);

            final UncheckedSQLException dupWrapper = new UncheckedSQLException(dupSql);
            final IOException cleanupFailure = new IOException("dup-cleanup");
            dupWrapper.addSuppressed(cleanupFailure);

            final Throwable collected = DaoUtil.collectSubmittedTaskFailure(primaryWrapper, new ExecutionException(dupWrapper));
            assertSame(primaryWrapper, collected);
            assertEquals(0, primaryWrapper.getSuppressed().length, "wrapped duplicate already suppressed on unwrapped primary must not be re-added");
            assertTrue(Arrays.asList(dupSql.getSuppressed()).contains(cleanupFailure), "cleanup failure on wrapper must transfer to underlying dupSql");

            // Same-identity wrappers in collectSubmittedTaskFailure must not self-suppress, and must transfer cleanup failures.
            final SQLException sharedSql = new SQLException("shared-sql");
            final CompletionException firstCarrier = new CompletionException(sharedSql);
            final CompletionException secondCarrier = new CompletionException(sharedSql);
            final IOException secondCleanup = new IOException("second-cleanup");
            secondCarrier.addSuppressed(secondCleanup);

            final Throwable sameCollected = DaoUtil.collectSubmittedTaskFailure(firstCarrier, new ExecutionException(secondCarrier));
            assertSame(firstCarrier, sameCollected);
            assertEquals(0, firstCarrier.getSuppressed().length);
            assertTrue(Arrays.asList(sharedSql.getSuppressed()).contains(secondCleanup));
        }
    }

    interface PinnedSimpleDao extends Dao<SimpleEntity, PinnedSimpleDao> {
    }

    interface StringTargetDao extends Dao<String, StringTargetDao> {
    }

    @Table("join_observer_child")
    public static class JoinObserverChild {
        private Long parentId;
        private String label;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("join_observer_parent")
    public static class JoinObserverParent {
        @Id
        private Long id;
        @JoinedBy("id = parentId")
        private List<JoinObserverChild> ones;

        public JoinObserverParent() {
        }

        public JoinObserverParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<JoinObserverChild> getOnes() {
            return ones;
        }

        public void setOnes(final List<JoinObserverChild> ones) {
            this.ones = ones;
        }
    }

    interface JoinObserverParentDao extends Dao<JoinObserverParent, JoinObserverParentDao>, JoinEntityHelper<JoinObserverParent, JoinObserverParentDao> {
    }

    interface JoinObserverParentUncheckedDao extends UncheckedDao<JoinObserverParent, JoinObserverParentUncheckedDao>,
            UncheckedJoinEntityHelper<JoinObserverParent, JoinObserverParentUncheckedDao> {
    }

    interface UncheckedJoinOnlyHelper extends UncheckedJoinEntityHelper<JoinObserverParent, JoinObserverParentUncheckedDao> {
    }

    interface CheckedReadOnlyParentDao extends ReadOnlyDao<JoinObserverParent, CheckedReadOnlyParentDao> {
    }

    interface BridgeListBase {
        List<String> list(String a, String b);
    }

    interface BridgeListSubDao extends BridgeListBase {
        @Override
        default ArrayList<String> list(final String a, final String b) {
            return new ArrayList<>();
        }

        default List<String> list(final Collection<String> a, final String b) {
            return List.of();
        }
    }

    private static final String LONG_MIXED_COLUMN = "longColumnName" + "x".repeat(120);
    private static final String LONG_UPPER_COLUMN = "LONGCOLUMNNAME" + "X".repeat(120);
    private static final String LONG_OTHER_MIXED_COLUMN = "lONGcOLUMNnAME" + "x".repeat(120);

    public static class MixedCaseColumnBean {
        private String longColumnNamexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx;

        @com.landawn.abacus.annotation.Column("longColumnName"
                + "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx")
        private String myField;

        public String getLongColumnNamexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx() {
            return longColumnNamexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx;
        }

        public void setLongColumnNamexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx(
                final String value) {
            this.longColumnNamexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx = value;
        }

        public String getMyField() {
            return myField;
        }

        public void setMyField(final String myField) {
            this.myField = myField;
        }
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testCheckMissingJoinKeysAndCollectAbsent_EdgeBranches() {
        final JoinObserverParentDao dao = mock(JoinObserverParentDao.class);
        final JoinObserverParent entity = new JoinObserverParent(null);
        final List<String> absent = new ArrayList<>();

        // Single-entity overload: null tableName with non-null daoInterface returns false
        doReturn(JoinObserverParentDao.class).when(dao).targetDaoInterface();
        doReturn(JoinObserverParent.class).when(dao).targetEntityClass();
        doReturn(null).when(dao).targetTableName();
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), entity, absent));

        // Collection overload: empty entities uses dao.targetEntityClass() -> null returns false
        doReturn(null).when(dao).targetEntityClass();
        doReturn("join_observer_parent").when(dao).targetTableName();
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(), absent));

        // Collection overload: non-null daoInterface & entityClass with null tableName returns false
        doReturn(JoinObserverParent.class).when(dao).targetEntityClass();
        doReturn(null).when(dao).targetTableName();
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(), absent));

        // Single-entity overload: real entity property with null value and no @JoinedBy (join == null)
        doReturn("join_observer_parent").when(dao).targetTableName();
        absent.clear();
        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("id"), entity, absent));
        assertEquals(List.of("id"), absent);

        // Single-entity overload: real @JoinedBy property with null value (join != null)
        absent.clear();
        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), new JoinObserverParent(1L), absent));
        assertEquals(List.of("ones"), absent);
    }

    @Test
    public void testGetRefreshSelectPropNames_BothNullReturnsEmptySet() {
        assertTrue(DaoUtil.getRefreshSelectPropNames(null, null).isEmpty());
    }

    @Test
    public void testHasApplicationListOverride_IgnoresBridgeAndNonConditionSecondParam() {
        final Object proxy = Proxy.newProxyInstance(DaoUtilTest.class.getClassLoader(), new Class<?>[] { BridgeListSubDao.class },
                (target, method, args) -> null);
        assertFalse(DaoUtil.hasApplicationListOverride(proxy));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testIncludeSourceJoinPropNames_NullAndNonBeanTargetEntityClass() {
        final JoinObserverParentDao dao = mock(JoinObserverParentDao.class);
        doReturn(JoinObserverParentDao.class).when(dao).targetDaoInterface();
        doReturn("t").when(dao).targetTableName();

        final JoinInfo joinInfo = mock(JoinInfo.class);
        when(joinInfo.sourcePropNames()).thenReturn(List.of("id"));

        try (MockedStatic<JoinInfo> joinInfoStatic = Mockito.mockStatic(JoinInfo.class)) {
            joinInfoStatic.when(
                    () -> JoinInfo.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(List.of("ones"));
            joinInfoStatic.when(() -> JoinInfo.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                    .thenReturn(Map.of("ones", joinInfo));

            // targetEntityClass == null
            doReturn(null).when(dao).targetEntityClass();
            assertEquals(List.of("name", "id"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), JoinObserverChild.class));
            assertEquals(List.of("name", "id"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), List.of(JoinObserverChild.class)));
            assertEquals(List.of("name", "id"), DaoUtil.includeAllSourceJoinPropNames(dao, List.of("name")));

            // non-bean targetEntityClass (String.class)
            doReturn(String.class).when(dao).targetEntityClass();
            assertEquals(List.of("name", "id"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), JoinObserverChild.class));
            assertEquals(List.of("name", "id"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), List.of(JoinObserverChild.class)));
            assertEquals(List.of("name", "id"), DaoUtil.includeAllSourceJoinPropNames(dao, List.of("name")));
        }
    }

    @Test
    public void testContainsSourcePropAndSelectedProperty_FallbackAndNullBeanInfo() {
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(MixedCaseColumnBean.class);
        assertFalse(DaoUtil.containsSourceProp(null, List.of("other"), "myField"));
        assertFalse(DaoUtil.containsSourceProp(beanInfo, List.of("other"), "nonExistent"));
        assertNotNull(DaoUtil.selectedProperty(beanInfo, LONG_MIXED_COLUMN));
        assertNull(beanInfo.getPropInfo(LONG_UPPER_COLUMN));
        assertEquals("myField", DaoUtil.selectedProperty(beanInfo, LONG_UPPER_COLUMN).name);
        assertNull(beanInfo.getPropInfo(LONG_OTHER_MIXED_COLUMN));
        assertEquals("myField", DaoUtil.selectedProperty(beanInfo, LONG_OTHER_MIXED_COLUMN).name);
        assertNull(DaoUtil.selectedProperty(beanInfo, "totally_unknown_column"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testAwaitAll_RepeatedInterruptsCancelledFutureWithoutTasksAndDuplicateSameException() throws Exception {
        try {
            // Repeated InterruptedException with tasks == null
            final Future<Void> twoInterrupts = mock(Future.class);
            when(twoInterrupts.get()).thenThrow(new InterruptedException("first")).thenThrow(new InterruptedException("second")).thenReturn(null);
            final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                    () -> DaoUtil.complete(List.of(ContinuableFuture.wrap(twoInterrupts))));
            assertEquals("first", thrown.getCause().getMessage());
            assertTrue(Thread.interrupted());

            // Cancelled future with tasks == null
            final ContinuableFuture<Void> cancelled = ContinuableFuture.run(() -> {
            }, r -> {
            });
            assertTrue(cancelled.cancel(true));
            assertThrows(CancellationException.class, () -> DaoUtil.complete(List.of(cancelled)));

            // Two futures failing with the exact same SQLException instance
            final SQLException shared = new SQLException("same-instance");
            final ContinuableFuture<Void> f1 = ContinuableFuture.run(() -> {
                throw shared;
            }, Runnable::run);
            final ContinuableFuture<Void> f2 = ContinuableFuture.run(() -> {
                throw shared;
            }, Runnable::run);
            final SQLException result = assertThrows(SQLException.class, () -> DaoUtil.complete(List.of(f1, f2)));
            assertSame(shared, result);
            assertEquals(0, result.getSuppressed().length);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void testCollectSubmittedTaskFailure_AlreadySuppressedIdentityAndCauseLessExecutionException() {
        final RuntimeException primary = new RuntimeException("primary");
        final SQLException sql = new SQLException("dup-sql");
        primary.addSuppressed(new UncheckedSQLException(sql));

        // secondary == identity while existing suppressed is a wrapper of identity
        assertSame(primary, DaoUtil.collectSubmittedTaskFailure(primary, sql));
        assertEquals(1, primary.getSuppressed().length);

        // ExecutionException with null cause
        final ExecutionException noCause = new ExecutionException("empty", null);
        assertSame(primary, DaoUtil.collectSubmittedTaskFailure(primary, noCause));
        assertEquals(2, primary.getSuppressed().length);
        assertSame(noCause, primary.getSuppressed()[1]);

        // Unchecked carrier wrapping IOException transfers suppressed to UncheckedIOException via targetCause
        final IOException io = new IOException("disk");
        final ExecutionException carrier = new ExecutionException(io);
        final SQLException cleanup = new SQLException("cleanup");
        carrier.addSuppressed(cleanup);
        final UncheckedIOException converted = assertThrows(UncheckedIOException.class, () -> DaoUtil.throwUncheckedSQLException.accept(carrier));
        assertSame(io, converted.getCause());
        assertEquals(1, converted.getSuppressed().length);
        assertSame(cleanup, converted.getSuppressed()[0]);
    }
}
