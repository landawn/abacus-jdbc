package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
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
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.condition.Condition;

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
    void multiJoinDeletesRequireADataSourceBeforeDispatch(final boolean unchecked) throws SQLException {
        final JoinEntityDeleteOps<Parent, ?> target = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : dao;
        doReturn(Parent.class).when(target).targetEntityClass();
        doReturn(unchecked ? UncheckedParentDao.class : ParentDao.class).when(target).targetDaoInterface();
        doReturn("parent").when(target).targetTableName();
        doReturn(null).when((DaoBase<Parent, ?>) target).dataSource();
        doReturn(executor).when(target).executor();

        assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parent, Task.class));
        assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parents, Task.class));
        assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parent, names, true));
        assertThrows(IllegalStateException.class, () -> target.deleteJoinEntities(parents, names, true));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent, true));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents, true));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parent, executor));
        assertThrows(IllegalStateException.class, () -> target.deleteAllJoinEntities(parents, executor));
        verifyNoInteractions(executor);
        verify(target, never()).deleteJoinEntities(eq(parent), nullable(String.class));
        verify(target, never()).deleteJoinEntities(eq(parents), nullable(String.class));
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
    void emptyOwnerSnapshotStillValidatesExplicitRelationshipNames() {
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(emptyingOwners(), List.of("missing")));
        verify(dao, never()).dataSource();
    }

    @ParameterizedTest
    @ValueSource(strings = { "load", "loadAbsent", "delete", "deleteNames", "loadAll", "loadAllAbsent", "deleteAll", "loadAllAsync", "loadAllAbsentAsync",
            "deleteAllAsync" })
    void emptyOwnerSnapshotNeedsNoJoinWork(final String operation) throws SQLException {
        final List<Parent> owners = emptyingOwners();
        switch (operation) {
            case "load" -> dao.loadJoinEntities(owners, Task.class, List.of("id"));
            case "loadAbsent" -> dao.loadJoinEntitiesIfAbsent(owners, Task.class, List.of("id"));
            case "delete" -> assertEquals(0, dao.deleteJoinEntities(owners, Task.class));
            case "deleteNames" -> assertEquals(0, dao.deleteJoinEntities(owners, names));
            case "loadAll" -> dao.loadAllJoinEntities(owners);
            case "loadAllAbsent" -> dao.loadAllJoinEntitiesIfAbsent(owners);
            case "deleteAll" -> assertEquals(0, dao.deleteAllJoinEntities(owners));
            case "loadAllAsync" -> dao.loadAllJoinEntities(owners, executor);
            case "loadAllAbsentAsync" -> dao.loadAllJoinEntitiesIfAbsent(owners, executor);
            case "deleteAllAsync" -> assertEquals(0, dao.deleteAllJoinEntities(owners, executor));
            default -> throw new AssertionError(operation);
        }

        assertTrue(owners.isEmpty());
        if (!"deleteNames".equals(operation)) {
            verify(dao, never()).targetEntityClass();
        }
        verify(dao, never()).dataSource();
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void emptyPropertySnapshotSkipsDispatchAndRouting(final boolean batch, final boolean async) throws SQLException {
        final List<String> load = emptying(List.of("created"));
        final List<String> absent = emptying(List.of("created"));
        final List<String> delete = emptying(List.of("created"));
        if (batch) {
            if (async) {
                dao.loadJoinEntities(parents, load, executor);
                dao.loadJoinEntitiesIfAbsent(parents, absent, executor);
                assertEquals(0, dao.deleteJoinEntities(parents, delete, executor));
            } else {
                dao.loadJoinEntities(parents, load);
                dao.loadJoinEntitiesIfAbsent(parents, absent);
                assertEquals(0, dao.deleteJoinEntities(parents, delete));
            }
        } else if (async) {
            dao.loadJoinEntities(parent, load, executor);
            dao.loadJoinEntitiesIfAbsent(parent, absent, executor);
            assertEquals(0, dao.deleteJoinEntities(parent, delete, executor));
        } else {
            dao.loadJoinEntities(parent, load);
            dao.loadJoinEntitiesIfAbsent(parent, absent);
            assertEquals(0, dao.deleteJoinEntities(parent, delete));
        }

        assertTrue(load.isEmpty() && absent.isEmpty() && delete.isEmpty());
        verify(dao, never()).loadJoinEntities(eq(parent), nullable(String.class));
        verify(dao, never()).loadJoinEntities(eq(parents), nullable(String.class));
        verify(dao, never()).deleteJoinEntities(eq(parent), nullable(String.class));
        verify(dao, never()).deleteJoinEntities(eq(parents), nullable(String.class));
        verify(dao, never()).targetEntityClass();
        verify(dao, never()).dataSource();
        verifyNoInteractions(executor);
    }

    @Test
    void emptyPropertySnapshotStillRejectsNullOwners() {
        final List<Parent> invalid = Collections.singletonList(null);
        final List<String> one = List.of("created");
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(invalid, emptying(one)));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(invalid, emptying(one), executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(invalid, emptying(one)));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(invalid, emptying(one), executor));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(invalid, emptying(one)));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(invalid, emptying(one), executor));
        verify(dao, never()).dataSource();
        verifyNoInteractions(executor);
    }

    @Test
    void emptyPropertySelectionValidatesOnlyOwnersStillPresentWhenIterationStarts() throws SQLException {
        final List<Parent> live = new ArrayList<>(parents) {
            @Override
            public java.util.Iterator<Parent> iterator() {
                clear();
                return super.iterator();
            }
        };
        dao.loadJoinEntities(live, List.of());
        assertTrue(live.isEmpty());
        live.add(parent);
        assertEquals(0, dao.deleteJoinEntities(live, List.of(), executor));
        assertTrue(live.isEmpty());
        dao.loadJoinEntities((Collection<Parent>) null, List.of());
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(java.util.Arrays.asList(parent, null), List.of()));
        verify(dao, never()).dataSource();
        verifyNoInteractions(executor);
    }

    @Test
    void snapshotNameHelperNeverReturnsTheCallersCollection() {
        assertEquals(List.of(), JoinEntityReadOps.snapshotJoinEntityPropNames(null));
        final List<String> values = new ArrayList<>();
        final Collection<String> emptySnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(values);
        assertNotSame(values, emptySnapshot);
        assertTrue(emptySnapshot.isEmpty());

        // A live singleton is copied: names added to the caller's list afterwards do not reach the snapshot.
        values.add("created");
        final Collection<String> singleton = JoinEntityReadOps.snapshotJoinEntityPropNames(values);
        assertNotSame(values, singleton);
        values.add("assigned");
        assertEquals(List.of("created"), List.copyOf(singleton));
        assertTrue(emptySnapshot.isEmpty());

        values.add("created");
        assertEquals(names, List.copyOf(JoinEntityReadOps.snapshotJoinEntityPropNames(values)));
        assertEquals(3, values.size());
    }

    @Test
    void growingSingletonSelectionStillDeduplicatesTheSnapshotInEncounterOrder() throws SQLException {
        doReturn(source).when(dao).dataSource();
        final List<String> loaded = new ArrayList<>();
        for (final String name : names) {
            doAnswer(invocation -> {
                loaded.add(name);
                return null;
            }).when(dao).loadJoinEntities(parent, name);
        }
        dao.loadJoinEntities(parent, growing("created", "assigned"));
        assertEquals(names, loaded);
    }

    @Test
    void growingSingletonClassSelectionStillDeduplicatesTheSnapshotInEncounterOrder() {
        assertEquals(List.of(Task.class, Parent.class), List.copyOf(JoinEntityReadOps.distinctJoinEntityClasses(growing(Task.class, Parent.class))));
    }

    private static <E> List<E> growing(final E first, final E second) {
        return new ArrayList<>(List.of(first)) {
            @Override
            public Object[] toArray() {
                add(second);
                add(first);
                return super.toArray();
            }
        };
    }

    private List<Parent> emptyingOwners() {
        return emptying(parents);
    }

    private static <E> List<E> emptying(final List<E> initial) {
        return new ArrayList<>(initial) {
            @Override
            public Object[] toArray() {
                // A filtered view can lose its last element while the snapshot is taken.
                clear();
                return super.toArray();
            }
        };
    }

    @Test
    void deleteRouting_cannotReplaceValidatedPropertiesWithAnUnrequestedRelationship() throws SQLException {
        final Set<String> requested = new LinkedHashSet<>(names);
        doAnswer(invocation -> {
            requested.clear();
            requested.add("details");
            return source;
        }).when(dao).dataSource();
        doReturn(1).when(dao).deleteJoinEntities(parents, "created");
        doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

        assertEquals(3, dao.deleteJoinEntities(parents, requested, Runnable::run));

        verify(dao, never()).deleteJoinEntities(parents, "details");
    }

    @ParameterizedTest
    @ValueSource(strings = { "type", "names", "executor" })
    void deleteRouting_cannotSubstituteAnUnrequestedOwner(final String overload) throws SQLException {
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        final List<Parent> requested = new ArrayList<>(parents);
        final Parent replacement = new Parent();
        replacement.setId(99);
        doAnswer(invocation -> {
            requested.set(0, replacement);
            return source;
        }).when(dao).dataSource();
        doReturn(1).when(dao).deleteJoinEntities(parents, "created");
        doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

        final int deleted = switch (overload) {
            case "type" -> dao.deleteJoinEntities(requested, Task.class);
            case "names" -> dao.deleteJoinEntities(Collections.unmodifiableList(requested), names);
            default -> dao.deleteJoinEntities(requested, names, Runnable::run);
        };

        assertSame(replacement, requested.get(0));
        assertEquals(3, deleted);
        verify(dao).deleteJoinEntities(parents, "created");
        verify(dao).deleteJoinEntities(parents, "assigned");
    }

    @Test
    void defaultExecutorLookup_cannotChangeRequestedDeleteOwnersOrNames() throws SQLException {
        final List<Parent> requested = new ArrayList<>(parents);
        final List<String> properties = new ArrayList<>(names);
        doAnswer(invocation -> {
            requested.clear();
            properties.clear();
            return (Executor) Runnable::run;
        }).when(dao).executor();
        doReturn(source).when(dao).dataSource();
        doReturn(1).when(dao).deleteJoinEntities(parents, "created");
        doReturn(2).when(dao).deleteJoinEntities(parents, "assigned");

        assertEquals(3, dao.deleteJoinEntities(requested, properties, true));
        assertTrue(requested.isEmpty());
        assertTrue(properties.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = { "routing", "executor", "ifAbsent" })
    void loadCallbacks_cannotReplaceTheOnlyRequestedProperty(final String callback) throws SQLException {
        final List<String> requested = new ArrayList<>(List.of("created"));
        doAnswer(invocation -> {
            requested.set(0, "details");
            return (Executor) Runnable::run;
        }).when(dao).executor();
        doAnswer(invocation -> {
            requested.set(0, "details");
            return source;
        }).when(dao).dataSource();
        doNothing().when(dao).loadJoinEntities(parent, "created");
        doNothing().when(dao).loadJoinEntities(parent, "details");

        if ("ifAbsent".equals(callback)) {
            doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "created");
            doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "details");

            dao.loadJoinEntitiesIfAbsent(parent, requested, true);

            verify(dao).loadJoinEntitiesIfAbsent(parent, "created");
            verify(dao, never()).loadJoinEntitiesIfAbsent(parent, "details");
            return;
        } else if ("executor".equals(callback)) {
            dao.loadJoinEntities(parent, requested, true);
        } else {
            dao.loadJoinEntities(parent, requested, Runnable::run);
        }

        verify(dao).loadJoinEntities(parent, "created");
        verify(dao, never()).loadJoinEntities(parent, "details");
    }

    @Test
    void parentLookupUsesTheValidatedProjectionWhenRoutingClearsTheCallerList() throws SQLException {
        final Condition condition = mock(Condition.class);
        final List<String> columns = new ArrayList<>(List.of("id"));
        doAnswer(invocation -> {
            columns.clear();
            return source;
        }).when(dao).dataSource();
        doReturn(List.of()).when(dao).list(List.of("id"), condition);

        dao.list(columns, Task.class, condition);

        assertTrue(columns.isEmpty());
        verify(dao).list(List.of("id"), condition);
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "classes", "all" })
    void batchGetRetainsRequestedIdsAndColumnsThroughRouting(final String overload) throws SQLException {
        final ParentCrudDao crud = mock(ParentCrudDao.class, CALLS_REAL_METHODS);
        doReturn(Parent.class).when(crud).targetEntityClass();
        doReturn(ParentCrudDao.class).when(crud).targetDaoInterface();
        doReturn("parent").when(crud).targetTableName();
        final List<String> columns = new ArrayList<>(List.of("id"));
        final List<Long> ids = new ArrayList<>(List.of(7L));
        doAnswer(invocation -> {
            columns.clear();
            ids.set(0, 99L);
            return source;
        }).when(crud).dataSource();
        doReturn(List.of()).when(crud).batchGet(List.of(7L), List.of("id"), 3);

        switch (overload) {
            case "class" -> crud.batchGet(ids, columns, Task.class, 3);
            case "classes" -> crud.batchGet(ids, columns, List.of(Task.class, Details.class), 3);
            default -> crud.batchGet(ids, columns, true, 3);
        }

        assertTrue(columns.isEmpty());
        assertEquals(List.of(99L), ids);
        verify(crud).batchGet(List.of(7L), List.of("id"), 3);
    }

    @ParameterizedTest
    @ValueSource(strings = { "names", "executor", "parallel", "ifAbsent", "all", "allIfAbsent" })
    void loadsRetainTheSameOwnersThroughRoutingAndExecutorLookup(final String overload) throws SQLException {
        final List<Parent> requested = new ArrayList<>(parents);
        doAnswer(invocation -> {
            requested.clear();
            return source;
        }).when(dao).dataSource();
        doAnswer(invocation -> {
            requested.clear();
            return (Executor) Runnable::run;
        }).when(dao).executor();

        switch (overload) {
            case "names" -> dao.loadJoinEntities(Collections.unmodifiableList(requested), names);
            case "executor" -> dao.loadJoinEntities(requested, names, Runnable::run);
            case "parallel" -> dao.loadJoinEntities(requested, names, true);
            case "ifAbsent" -> dao.loadJoinEntitiesIfAbsent(requested, names, Runnable::run);
            case "all" -> dao.loadAllJoinEntities(requested, true);
            default -> dao.loadAllJoinEntitiesIfAbsent(requested, true);
        }

        assertTrue(requested.isEmpty());
        final ArgumentCaptor<Collection<Parent>> owners = ArgumentCaptor.captor();
        verify(dao).loadJoinEntities(owners.capture(), eq("created"), isNull());
        verify(dao).loadJoinEntities(owners.capture(), eq("assigned"), isNull());
        assertSame(parent, owners.getValue().iterator().next());
        assertSame(owners.getAllValues().getFirst(), owners.getValue());
    }

    @Test
    void conditionalLoadCapturesTheProjectionAndPropertiesBeforeMetadataLookup() throws SQLException {
        final List<String> columns = new ArrayList<>(List.of("id"));
        final List<String> requested = new ArrayList<>();
        doAnswer(invocation -> {
            columns.clear();
            requested.clear();
            return Parent.class;
        }).when(dao).targetEntityClass();

        dao.loadJoinEntitiesIfAbsent(parent, "created", columns);
        verify(dao).loadJoinEntities(parent, "created", List.of("id"));
        requested.add("assigned");
        dao.loadJoinEntitiesIfAbsent(parent, requested);
        verify(dao).loadJoinEntities(parent, "assigned", null);
    }

    @Test
    void classLoadersShareOneSnapshotOfTheCurrentBatch() throws SQLException {
        final List<Parent> requested = new ArrayList<>(parents);
        doAnswer(invocation -> {
            requested.clear();
            return null;
        }).when(dao).loadJoinEntities(parents, Task.class);
        doNothing().when(dao).loadJoinEntities(parents, Details.class);

        JoinLoader.loadBatches(dao, requested, List.of(Task.class, Details.class), 3);

        assertTrue(requested.isEmpty());
        final ArgumentCaptor<Collection<Parent>> owners = ArgumentCaptor.captor();
        verify(dao).loadJoinEntities(owners.capture(), eq(Task.class));
        verify(dao).loadJoinEntities(owners.capture(), eq(Details.class));
        assertSame(parent, owners.getValue().iterator().next());
        assertSame(owners.getAllValues().getFirst(), owners.getValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void loadByTypeRetainsBothTheOwnersAndTheRequestedColumns(final boolean ifAbsent) throws SQLException {
        final List<Parent> requested = new ArrayList<>(parents);
        final List<String> columns = new ArrayList<>(List.of("id"));
        doAnswer(invocation -> {
            requested.clear();
            columns.clear();
            return source;
        }).when(dao).dataSource();

        if (ifAbsent) {
            dao.loadJoinEntitiesIfAbsent(requested, Task.class, columns);
        } else {
            dao.loadJoinEntities(requested, Task.class, columns);
        }

        assertTrue(requested.isEmpty());
        assertTrue(columns.isEmpty());
        verify(dao).loadJoinEntities(parents, "created", List.of("id"));
        verify(dao).loadJoinEntities(parents, "assigned", List.of("id"));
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
    void deleteWithoutAnInitialRoute_failsWithoutResolvingDataSourceTwice(final boolean batch) throws SQLException {
        // F044: multi-property executor deletes resolve dataSource() once; if it is null, fail fast without
        // re-querying dataSource() or running any delete/executor work.
        doReturn(null, source).when(dao).dataSource();
        if (batch) {
            assertThrows(IllegalStateException.class, () -> dao.deleteJoinEntities(parents, names, executor));
            verify(dao, never()).deleteJoinEntities(parents, "created");
            verify(dao, never()).deleteJoinEntities(parents, "assigned");
        } else {
            assertThrows(IllegalStateException.class, () -> dao.deleteJoinEntities(parent, names, executor));
            verify(dao, never()).deleteJoinEntities(parent, "created");
            verify(dao, never()).deleteJoinEntities(parent, "assigned");
        }
        verify(dao).dataSource();
        verifyNoInteractions(executor);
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

    private interface ParentCrudDao extends CrudDao<Parent, Long, ParentCrudDao>, CrudJoinEntityHelper<Parent, Long, ParentCrudDao> {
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
