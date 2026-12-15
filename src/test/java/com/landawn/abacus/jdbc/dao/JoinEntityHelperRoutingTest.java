package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;

import lombok.Data;

@Tag("base-test")
@SuppressWarnings("deprecation")
class JoinEntityHelperRoutingTest {
    private final ParentDao dao = mock(ParentDao.class, CALLS_REAL_METHODS);
    private final DataSource source = mock(DataSource.class);
    private final Parent parent = new Parent();
    private final List<Parent> parents = List.of(parent);
    private final Executor executor = mock(Executor.class);
    private final List<String> names = List.of("created", "assigned");

    JoinEntityHelperRoutingTest() {
        doReturn(Parent.class).when(dao).targetEntityClass();
        doReturn(ParentDao.class).when(dao).targetDaoInterface();
        doReturn("parent").when(dao).targetTableName();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadByType_pinsOneRouteForBothRelationshipsAndAlwaysReleasesIt(final boolean fail) throws SQLException {
        final List<String> selection = List.of("id");
        final SQLException failure = new SQLException("second load failed");
        doReturn(source).when(dao).dataSource();
        for (final String name : names) {
            doAnswer(invocation -> {
                assertSame(source, DaoUtil.pinnedDataSource(dao));
                if (fail && "assigned".equals(name)) {
                    throw failure;
                }
                return null;
            }).when(dao).loadJoinEntities(parents, name, selection);
        }

        if (fail) {
            assertSame(failure, assertThrows(SQLException.class, () -> dao.loadJoinEntities(parents, Task.class, selection)));
        } else {
            dao.loadJoinEntities(parents, Task.class, selection);
        }
        verify(dao).dataSource();
        verify(dao).loadJoinEntities(parents, "created", selection);
        verify(dao).loadJoinEntities(parents, "assigned", selection);
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void loadIfAbsentByType_pinsBothMissingRelationshipsForTheBatch() throws SQLException {
        doReturn(source).when(dao).dataSource();
        for (final String name : names) {
            doAnswer(invocation -> {
                assertSame(source, DaoUtil.pinnedDataSource(dao));
                return null;
            }).when(dao).loadJoinEntitiesIfAbsent(parents, name, null);
        }

        dao.loadJoinEntitiesIfAbsent(parents, Task.class, null);

        verify(dao).loadJoinEntitiesIfAbsent(parents, "created", null);
        verify(dao).loadJoinEntitiesIfAbsent(parents, "assigned", null);
        verify(dao).dataSource();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void uncheckedLoadByType_pinsBothRelationshipsForTheSameEntity() {
        final UncheckedParentDao unchecked = mock(UncheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(Parent.class).when(unchecked).targetEntityClass();
        doReturn(UncheckedParentDao.class).when(unchecked).targetDaoInterface();
        doReturn("parent").when(unchecked).targetTableName();
        doReturn(source).when(unchecked).dataSource();
        final List<String> selection = List.of("id");
        for (final String name : names) {
            doAnswer(invocation -> {
                assertSame(source, DaoUtil.pinnedDataSource(unchecked));
                return null;
            }).when(unchecked).loadJoinEntities(parent, name, selection);
        }

        unchecked.loadJoinEntities(parent, Task.class, selection);

        verify(unchecked).loadJoinEntities(parent, "created", selection);
        verify(unchecked).loadJoinEntities(parent, "assigned", selection);
        verify(unchecked).dataSource();
        assertNull(DaoUtil.pinnedDataSource(unchecked));
    }

    @Test
    void loadIfAbsentByType_singleRelationshipDelegatesWithoutLookingUpARoute() throws SQLException {
        final List<String> selection = List.of("parentId");
        doNothing().when(dao).loadJoinEntitiesIfAbsent(parents, "details", selection);
        dao.loadJoinEntitiesIfAbsent(parents, Details.class, selection);
        verify(dao).loadJoinEntitiesIfAbsent(parents, "details", selection);
        verify(dao, never()).dataSource();
    }

    @Test
    void absentJoins_preserveUnknownNamesForValidationAndSkipLoadedProperties() {
        final List<String> requested = List.of("unknown", "created", "assigned", "details");
        final List<String> single = new ArrayList<>();
        final List<String> batch = new ArrayList<>();
        parent.setCreated(List.of(new Task()));

        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, requested, parent, single));
        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, requested, parents, batch));

        assertEquals(List.of("unknown", "assigned", "details"), single);
        assertEquals(single, batch);
        verify(dao, never()).dataSource();
    }

    @Test
    void loadIfAbsent_skipsAlreadyPopulatedRelationshipsForListsAndSets() throws SQLException {
        final Parent known = new Parent();
        known.setCreated(List.of());
        known.setAssigned(List.of());
        final List<String> selection = List.of("id");
        doNothing().when(dao).loadJoinEntities(parents, "created", selection);

        dao.loadJoinEntitiesIfAbsent(List.of(parent, known, known), "created", selection);
        verify(dao).loadJoinEntities(parents, "created", selection);
        dao.loadJoinEntitiesIfAbsent(Set.of(known), "assigned", selection);
        dao.loadJoinEntitiesIfAbsent(List.of(known), Task.class, selection);
        verify(dao, never()).loadJoinEntities(List.of(known), "assigned", selection);
        verify(dao, never()).dataSource();
    }

    @Test
    void emptyRequests_skipRoutingButStillValidateRequestedProperties() throws SQLException {
        JoinEntityReadOps.checkJoinEntityPropNames(dao, List.of());
        verifyNoInteractions(dao);
        final List<Parent> empty = List.of();
        dao.loadJoinEntities(empty, List.of(), executor);
        assertEquals(0, dao.deleteJoinEntities(empty, List.of()));
        assertEquals(0, dao.deleteJoinEntities(empty, names, executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(empty, List.of("missing"), executor));
        verify(dao, never()).dataSource();
        verifyNoInteractions(executor);
    }

    @Test
    void deleteOneRelationship_insideTransactionUsesPinnedSourceAndSkipsSubmission() throws SQLException {
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        doReturn(source).when(dao).dataSource();
        doAnswer(invocation -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            return 3;
        }).when(dao).deleteJoinEntities(parents, "assigned");

        final SqlTransaction transaction = JdbcUtil.beginTransaction(source);
        try {
            assertEquals(3, dao.deleteJoinEntities(parents, List.of("assigned", "assigned"), executor));
            assertNull(DaoUtil.pinnedDataSource(dao));
            verifyNoInteractions(executor);
        } finally {
            transaction.rollbackIfNotCommitted();
        }
        verify(connection).rollback();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void deleteWithoutAnInitialRoute_resolvesAgainForTheSequentialTransaction(final boolean batch) throws SQLException {
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        doReturn(null, source).when(dao).dataSource();
        if (batch) {
            doReturn(1).when(dao).deleteJoinEntities(parents, "created");
            doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");
            assertEquals(3, dao.deleteJoinEntities(parents, names, executor));
        } else {
            doReturn(3).when(dao).deleteJoinEntities(parent, "created");
            doReturn(4).when(dao).deleteJoinEntities(parent, "assigned");
            assertEquals(7, dao.deleteJoinEntities(parent, names, executor));
        }
        verifyNoInteractions(executor);
        verify(connection).commit();
        verify(connection).close();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void sequentialLoad_stopsAtSqlFailureAndRespectsTheDaoExceptionContract() throws SQLException {
        final SQLException failure = new SQLException("load failed");
        doThrow(failure).when(dao).loadJoinEntities(parent, "created");
        assertSame(failure, assertThrows(SQLException.class, () -> dao.loadJoinEntities(parent, names, executor)));
        verify(dao, never()).loadJoinEntities(parent, "assigned");

        final UncheckedParentDao unchecked = mock(UncheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(Parent.class).when(unchecked).targetEntityClass();
        doReturn(UncheckedParentDao.class).when(unchecked).targetDaoInterface();
        doReturn("parent").when(unchecked).targetTableName();
        doAnswer(invocation -> {
            throw failure;
        }).when(unchecked).loadJoinEntities(parent, "created");
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> unchecked.loadJoinEntities(parent, names, executor)).getCause());
        verify(unchecked, never()).loadJoinEntities(parent, "assigned");
        verifyNoInteractions(executor);
    }

    private interface ParentDao extends Dao<Parent, ParentDao>, JoinEntityHelper<Parent, ParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    @Data
    public static class Parent {
        @Id
        private long id = 7;
        @JoinedBy("id=creatorId")
        private List<Task> created;
        @JoinedBy("id=assigneeId")
        private List<Task> assigned;
        @JoinedBy("id=parentId")
        private Details details;
    }

    @Data
    public static class Task {
        @Id
        private long id;
        private long creatorId;
        private long assigneeId;
    }

    @Data
    public static class Details {
        @Id
        private long parentId;
    }
}
