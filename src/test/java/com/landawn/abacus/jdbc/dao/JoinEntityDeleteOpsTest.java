package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.SqlTransaction;

/**
 * Unit tests for {@link JoinEntityDeleteOps} and {@link UncheckedJoinEntityDeleteOps}:
 * null {@code dataSource()} guards on multi-property vs single-property deletes and
 * primary-failure preservation when transaction rollback also fails.
 */
class JoinEntityDeleteOpsTest extends TestBase {

    private static final List<String> PROPERTIES = List.of("orders", "addresses");

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }

    @SuppressWarnings("unchecked")
    private static JoinEntityDeleteOps<Parent, ?> newDaoWithNullDataSource(final boolean unchecked) {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(null).when((DaoBase<Parent, ?>) dao).dataSource();
        return dao;
    }

    // ---- deleteJoinEntities by type / deleteAllJoinEntities with null DataSource ----

    @ParameterizedTest(name = "unchecked={0}")
    @CsvSource({ "false", "true" })
    @SuppressWarnings("deprecation")
    void singlePropertyByTypeRunsWithoutTransactionWhenDaoHasNoDataSource(final boolean unchecked) throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDaoWithNullDataSource(unchecked);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        doReturn(2).when(dao).deleteJoinEntities(parent, "orders");
        doReturn(2).when(dao).deleteJoinEntities(parents, "orders");

        try (MockedStatic<DaoUtil> metadata = mockStatic(DaoUtil.class,
                invocation -> invocation.getMethod().getName().equals("getJoinEntityPropNamesByType") ? List.of("orders")
                        : CALLS_REAL_METHODS.answer(invocation))) {
            assertEquals(2, dao.deleteJoinEntities(parent, Object.class));
            assertEquals(2, dao.deleteJoinEntities(parents, Object.class));
        }
    }

    @ParameterizedTest(name = "unchecked={0}, call={1}")
    @CsvSource({ "false, byType", "false, byTypeCollection", "false, all", "false, allParallel", "false, allExecutor", "false, allCollection",
            "false, allCollectionParallel", "false, allCollectionExecutor", "false, namesParallel", "false, namesCollectionParallel", "true, byType",
            "true, byTypeCollection", "true, all", "true, allParallel", "true, allExecutor", "true, allCollection", "true, allCollectionParallel",
            "true, allCollectionExecutor", "true, namesParallel", "true, namesCollectionParallel" })
    @SuppressWarnings("deprecation")
    void multiPropertyByTypeOrAllDeleteFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked, final String call) throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDaoWithNullDataSource(unchecked);
        final Executor executor = Runnable::run;
        doReturn(executor).when(dao).executor();
        doReturn(1).when(dao).deleteJoinEntities(any(Parent.class), anyString());
        doReturn(1).when(dao).deleteJoinEntities(anyCollection(), anyString());

        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent, new Parent());
        final Map<String, JoinInfo> joinInfoByName = new LinkedHashMap<>();
        PROPERTIES.forEach(name -> joinInfoByName.put(name, null));

        // This mocked DAO has no join metadata: report two join properties of the requested type, and let the name and
        // key checks (which skip a missing JoinInfo) see none.
        try (MockedStatic<DaoUtil> metadata = mockStatic(DaoUtil.class, invocation -> switch (invocation.getMethod().getName()) {
            case "getJoinEntityPropNamesByType" -> PROPERTIES;
            case "getEntityJoinInfo" -> joinInfoByName;
            default -> CALLS_REAL_METHODS.answer(invocation);
        });
             MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
                switch (call) {
                    case "byType" -> dao.deleteJoinEntities(parent, Object.class);
                    case "byTypeCollection" -> dao.deleteJoinEntities(parents, Object.class);
                    case "all" -> dao.deleteAllJoinEntities(parent);
                    case "allParallel" -> dao.deleteAllJoinEntities(parent, true);
                    case "allExecutor" -> dao.deleteAllJoinEntities(parent, executor);
                    case "allCollection" -> dao.deleteAllJoinEntities(parents);
                    case "allCollectionParallel" -> dao.deleteAllJoinEntities(parents, true);
                    case "allCollectionExecutor" -> dao.deleteAllJoinEntities(parents, executor);
                    case "namesParallel" -> dao.deleteJoinEntities(parent, PROPERTIES, true);
                    case "namesCollectionParallel" -> dao.deleteJoinEntities(parents, PROPERTIES, true);
                    default -> throw new AssertionError(call);
                }
            });
            assertTrue(e.getMessage().contains("dataSource()"), e.getMessage());
        }

        verify(dao, never()).deleteJoinEntities(any(Parent.class), anyString());
        verify(dao, never()).deleteJoinEntities(anyCollection(), anyString());
    }

    // ---- deleteJoinEntities by property names with null DataSource ----

    @ParameterizedTest(name = "unchecked={0}, collection={1}, executor={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    @SuppressWarnings("deprecation")
    void singlePropertyNameDeleteRunsWithoutTransactionWhenDaoHasNoDataSource(final boolean unchecked, final boolean collection, final boolean useExecutor)
            throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDaoWithNullDataSource(unchecked);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final List<String> properties = List.of("orders");
        final Executor executor = Runnable::run;

        if (collection) {
            doReturn(2).when(dao).deleteJoinEntities(parents, "orders");
        } else {
            doReturn(2).when(dao).deleteJoinEntities(parent, "orders");
        }

        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final int deleted;
            if (collection) {
                deleted = useExecutor ? dao.deleteJoinEntities(parents, properties, executor) : dao.deleteJoinEntities(parents, properties);
            } else {
                deleted = useExecutor ? dao.deleteJoinEntities(parent, properties, executor) : dao.deleteJoinEntities(parent, properties);
            }

            assertEquals(2, deleted);
        }
    }

    @ParameterizedTest(name = "unchecked={0}, collection={1}, executor={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    @SuppressWarnings("deprecation")
    void multiPropertyNameDeleteFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked, final boolean collection, final boolean useExecutor)
            throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDaoWithNullDataSource(unchecked);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final Executor executor = Runnable::run;

        doReturn(2).when(dao).deleteJoinEntities(any(Parent.class), anyString());
        doReturn(2).when(dao).deleteJoinEntities(anyCollection(), anyString());

        // This mocked DAO has no join metadata; the name and key checks see none.
        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
                if (collection) {
                    if (useExecutor) {
                        dao.deleteJoinEntities(parents, PROPERTIES, executor);
                    } else {
                        dao.deleteJoinEntities(parents, PROPERTIES);
                    }
                } else if (useExecutor) {
                    dao.deleteJoinEntities(parent, PROPERTIES, executor);
                } else {
                    dao.deleteJoinEntities(parent, PROPERTIES);
                }
            });
            assertTrue(e.getMessage().contains("dataSource()"), e.getMessage());
        }

        verify(dao, never()).deleteJoinEntities(any(Parent.class), anyString());
        verify(dao, never()).deleteJoinEntities(anyCollection(), anyString());
    }

    // ---- Transactional delete rollback failure preservation ----

    @ParameterizedTest(name = "unchecked={0}, collection={1}, byType={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    @SuppressWarnings("unchecked")
    void failedDeletePreservesItsCauseWhenTransactionRollbackAlsoFails(final boolean unchecked, final boolean collection, final boolean byType)
            throws SQLException {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final IllegalStateException primary = new IllegalStateException("delete failed");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        doThrow(rollbackFailure).when(connection).rollback();
        if (collection) {
            doThrow(primary).when(dao).deleteJoinEntities(parents, "orders");
        } else {
            doThrow(primary).when(dao).deleteJoinEntities(parent, "orders");
        }

        // The deletes of several names check every name against the join metadata (JoinInfo) first; this mocked DAO has none,
        // so the check is stubbed out here.
        try (MockedStatic<DaoUtil> metadata = mockStatic(DaoUtil.class,
                invocation -> invocation.getMethod().getName().equals("getJoinEntityPropNamesByType") ? PROPERTIES : CALLS_REAL_METHODS.answer(invocation));
             MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
                if (collection) {
                    if (byType) {
                        dao.deleteJoinEntities(parents, Object.class);
                    } else {
                        dao.deleteJoinEntities(parents, PROPERTIES);
                    }
                } else if (byType) {
                    dao.deleteJoinEntities(parent, Object.class);
                } else {
                    dao.deleteJoinEntities(parent, PROPERTIES);
                }
            });

            assertSame(primary, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertSame(rollbackFailure, thrown.getSuppressed()[0].getCause());
        }

        verify(connection).rollback();
        verify(connection, never()).commit();
        // Restoring auto-commit after a failed rollback could commit the unfinished deletion.
        verify(connection, never()).setAutoCommit(true);
        verify(connection).close();
        if (collection) {
            verify(dao, never()).deleteJoinEntities(parents, "addresses");
        } else {
            verify(dao, never()).deleteJoinEntities(parent, "addresses");
        }
    }

    // ---- Validation, pinning & capability checks ----

    @Table("del_child_one")
    public static class DelChildOne {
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

    @Table("del_child_two")
    public static class DelChildTwo {
        private Long parentId;
        private String detail;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getDetail() {
            return detail;
        }

        public void setDetail(final String detail) {
            this.detail = detail;
        }
    }

    @Table("del_parent")
    public static class DelParent {
        @Id
        private Long id;
        @JoinedBy("id = parentId")
        private List<DelChildOne> ones;
        @JoinedBy("id = parentId")
        private List<DelChildTwo> twos;

        public DelParent() {
        }

        public DelParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<DelChildOne> getOnes() {
            return ones;
        }

        public void setOnes(final List<DelChildOne> ones) {
            this.ones = ones;
        }

        public List<DelChildTwo> getTwos() {
            return twos;
        }

        public void setTwos(final List<DelChildTwo> twos) {
            this.twos = twos;
        }
    }

    interface DelParentDao extends Dao<DelParent, DelParentDao>, JoinEntityHelper<DelParent, DelParentDao> {
    }

    interface DelParentUncheckedDao extends UncheckedDao<DelParent, DelParentUncheckedDao>, UncheckedJoinEntityHelper<DelParent, DelParentUncheckedDao> {
    }

    interface UncheckedDelJoinOnly extends UncheckedJoinEntityHelper<DelParent, DelParentUncheckedDao> {
    }

    interface CheckedReadOnlyDelParentDao extends ReadOnlyDao<DelParent, CheckedReadOnlyDelParentDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testDeleteJoinEntities_NullFirstDataSourceInvokedOnlyOnce() {
        final JdbcDataSource realDs = new JdbcDataSource();
        realDs.setURL("jdbc:h2:mem:del_null_first_ds_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final DelParent p = new DelParent(1L);
        final DelParentDao jDao = mock(DelParentDao.class, CALLS_REAL_METHODS);
        final AtomicInteger jDsCalls = new AtomicInteger();
        doAnswer(inv -> jDsCalls.getAndIncrement() == 0 ? null : realDs).when(jDao).dataSource();
        doReturn(DelParentDao.class).when(jDao).targetDaoInterface();
        doReturn(DelParent.class).when(jDao).targetEntityClass();
        doReturn("del_parent").when(jDao).targetTableName();

        assertThrows(IllegalStateException.class, () -> jDao.deleteJoinEntities(p, List.of("ones", "twos"), Runnable::run));
        assertEquals(1, jDsCalls.get());

        jDsCalls.set(0);
        assertThrows(IllegalStateException.class, () -> jDao.deleteJoinEntities(List.of(p), List.of("ones", "twos"), Runnable::run));
        assertEquals(1, jDsCalls.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testDeleteInParallelNullEntityDoesNotInvokeExecutor() {
        final DelParentDao dao = mock(DelParentDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(dao).executor();

        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities((DelParent) null, List.of("ones"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities((DelParent) null, true));

        final DelParentUncheckedDao uDao = mock(DelParentUncheckedDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(uDao).executor();

        assertThrows(IllegalArgumentException.class, () -> uDao.deleteJoinEntities((DelParent) null, List.of("ones"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.deleteAllJoinEntities((DelParent) null, true));
    }

    @Test
    public void testDeleteJoinEntitiesPinsDataSourceInTransactionAndValidatesBeforeTxCheck() throws SQLException {
        // Part 1: dynamically routing dataSource() stays pinned across all property deletes in deleteInTransaction
        final JdbcDataSource ds1 = new JdbcDataSource();
        ds1.setURL("jdbc:h2:mem:pin_del_1_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource ds2 = new JdbcDataSource();
        ds2.setURL("jdbc:h2:mem:pin_del_2_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final DelParentDao routingDao = mock(DelParentDao.class, CALLS_REAL_METHODS);
        doReturn(DelParentDao.class).when(routingDao).targetDaoInterface();
        doReturn(DelParent.class).when(routingDao).targetEntityClass();
        doReturn("del_parent").when(routingDao).targetTableName();

        final AtomicInteger dsCallCount = new AtomicInteger();
        doAnswer(inv -> dsCallCount.getAndIncrement() % 2 == 0 ? ds1 : ds2).when(routingDao).dataSource();

        final List<DataSource> observedPinned = new ArrayList<>();
        final DelParent parent = new DelParent(1L);
        doAnswer(inv -> {
            observedPinned.add(DaoUtil.pinnedDataSource(routingDao));
            return 2;
        }).when(routingDao).deleteJoinEntities(parent, "ones");
        doAnswer(inv -> {
            observedPinned.add(DaoUtil.pinnedDataSource(routingDao));
            return 3;
        }).when(routingDao).deleteJoinEntities(parent, "twos");

        assertEquals(5, routingDao.deleteJoinEntities(parent, List.of("ones", "twos")));
        assertEquals(List.of(ds1, ds1), observedPinned, "both deletes inside deleteInTransaction must see the same pinned DataSource");
        assertNull(DaoUtil.pinnedDataSource(routingDao), "pin must be cleared after transaction completes");

        // Part 2: Executor overloads validate joinEntityPropNames, null elements, and join keys BEFORE JoinTasks.transactionState
        final DelParentDao strictDao = mock(DelParentDao.class, CALLS_REAL_METHODS);
        doReturn(DelParentDao.class).when(strictDao).targetDaoInterface();
        doReturn(DelParent.class).when(strictDao).targetEntityClass();
        doReturn("del_parent").when(strictDao).targetTableName();
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be called before argument/key validation");
        }).when(strictDao).dataSource();

        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(parent, List.of("unknownProp"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(new DelParent(null), List.of("ones"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(Arrays.asList(parent, null), List.of("ones"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(Arrays.asList(parent, null), List.of(), Runnable::run));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testDeleteJoinEntitiesRejectsNullElementEvenWhenJoinPropNamesEmpty() {
        final DelParentDao checkedDel = mock(DelParentDao.class, CALLS_REAL_METHODS);
        doReturn((Executor) Runnable::run).when(checkedDel).executor();
        final DelParentUncheckedDao uncheckedDel = mock(DelParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn((Executor) Runnable::run).when(uncheckedDel).executor();

        final List<DelParent> withNull = Arrays.asList(new DelParent(1L), null);
        for (final Collection<String> emptyNames : Arrays.<Collection<String>> asList(null, List.of())) {
            for (final JoinEntityDeleteOps<DelParent, ?> dao : List.<JoinEntityDeleteOps<DelParent, ?>> of(checkedDel, uncheckedDel)) {
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames)).getMessage().contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, Runnable::run)).getMessage()
                        .contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, false)).getMessage()
                        .contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, true)).getMessage()
                        .contains("entities"));
            }
        }
    }

    @Test
    void transactionExecutorDeletesRequireUncheckedReadsJustLikeSequentialDeletes() {
        final UncheckedDelJoinOnly dao = mock(UncheckedDelJoinOnly.class,
                withSettings().extraInterfaces(CheckedReadOnlyDelParentDao.class).defaultAnswer(CALLS_REAL_METHODS));
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:delete_capability_" + UUID.randomUUID());
        doReturn(ds).when((DaoBase<?, ?>) dao).dataSource();
        doReturn(DelParentUncheckedDao.class).when(dao).targetDaoInterface();
        doReturn(DelParent.class).when(dao).targetEntityClass();
        doReturn("del_parent").when(dao).targetTableName();
        final DelParent parent = new DelParent(1L);
        final List<String> names = List.of("ones", "twos");
        try (SqlTransaction tx = JdbcUtil.beginTransaction(ds)) {
            for (final UnsupportedOperationException error : List.of(
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(parent, names)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(parent, names, Runnable::run)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(List.of(parent), names)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(List.of(parent), names, Runnable::run)))) {
                assertTrue(error.getMessage().contains("UncheckedReadOps"));
            }
            tx.commit();
        }
    }
}
