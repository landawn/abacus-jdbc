package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

import lombok.Data;

@Tag("base-test")
@SuppressWarnings("deprecation")
class UncheckedJoinQueryFailureTest {

    private static ParentDao parentDao() {
        final ParentDao dao = mock(ParentDao.class, CALLS_REAL_METHODS);
        doReturn(Parent.class).when(dao).targetEntityClass();
        doReturn(ParentDao.class).when(dao).targetDaoInterface();
        doReturn("parent").when(dao).targetTableName();
        return dao;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void checkedFailureFromParentReadReleasesTheRouteAndRestoresTheOuterRead(final String name, final Consumer<ParentDao> query,
            final Consumer<ParentDao> parentRead) throws SQLException {
        final ParentDao outer = mock(ParentDao.class, CALLS_REAL_METHODS);
        final ParentDao dao = parentDao();
        final DataSource source = mock(DataSource.class);
        final SQLException failure = new SQLException("parent read failed", "40001");
        doReturn(source).when(dao).dataSource();

        // A custom delegate can throw a checked failure despite the narrower unchecked DAO signature.
        parentRead.accept(doAnswer(invocation -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            assertTrue(JoinTasks.isReadingParent(dao));
            assertFalse(JoinTasks.isReadingParent(outer));
            throw failure;
        }).when(dao));

        JoinTasks.callPinned(outer, () -> {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> query.accept(dao)).getCause());
            assertTrue(JoinTasks.isReadingParent(outer));
            assertFalse(JoinTasks.isReadingParent(dao));
            assertNull(DaoUtil.pinnedDataSource(dao));
            return null;
        });

        assertFalse(JoinTasks.isReadingParent(outer));
        verify(dao).dataSource();
        parentRead.accept(verify(dao));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("joinOperations")
    void checkedJoinFailureKeepsItsCauseAndDoesNotRetryOnTheExecutor(final String name, final Consumer<ParentDao> operation,
            final Consumer<ParentDao> delegate) {
        final ParentDao dao = parentDao();
        final SQLException failure = new SQLException("join failed", "40001");
        delegate.accept(doAnswer(invocation -> {
            throw failure;
        }).when(dao));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> operation.accept(dao)).getCause());
        delegate.accept(verify(dao));
        verify(dao, never()).executor();
    }

    @Test
    void emptyParallelSelectionSkipsExecutorAndSourceResolution() {
        final ParentDao dao = parentDao();
        final Parent parent = new Parent();
        dao.loadJoinEntities(parent, List.of(), true);
        dao.loadJoinEntitiesIfAbsent(parent, List.of(), true);

        verify(dao, never()).executor();
        verify(dao, never()).dataSource();
    }

    private static Stream<Arguments> joinOperations() {
        final Parent parent = new Parent();
        parent.setId(3L);
        final Parent loaded = new Parent();
        loaded.setChildren(List.of());
        final List<Parent> parents = List.of(parent);
        final List<String> selection = List.of("id");
        final List<String> names = List.of("children");

        return Stream.of(call("load by type", d -> d.loadJoinEntities(parent, Child.class, selection), d -> d.loadJoinEntities(parent, "children", selection)),
                call("batch load by type", d -> d.loadJoinEntities(parents, Child.class, selection), d -> d.loadJoinEntities(parents, "children", selection)),
                call("load by name", d -> d.loadJoinEntities(parent, names), d -> d.loadJoinEntities(parent, "children")),
                call("batch load by name", d -> d.loadJoinEntities(parents, names), d -> d.loadJoinEntities(parents, "children")),
                call("load missing", d -> d.loadJoinEntitiesIfAbsent(parent, "children", selection), d -> d.loadJoinEntities(parent, "children", selection)),
                call("load missing owners only", d -> d.loadJoinEntitiesIfAbsent(List.of(loaded, parent), "children", selection),
                        d -> d.loadJoinEntities(parents, "children", selection)),
                call("sequential load", d -> d.loadJoinEntities(parent, names, false), d -> d.loadJoinEntities(parent, names)),
                call("sequential batch load", d -> d.loadJoinEntities(parents, names, false), d -> d.loadJoinEntities(parents, names)),
                call("sequential load all", d -> d.loadAllJoinEntities(parent, false), d -> d.loadAllJoinEntities(parent)),
                call("sequential batch load all", d -> d.loadAllJoinEntities(parents, false), d -> d.loadAllJoinEntities(parents)),
                call("sequential load missing", d -> d.loadJoinEntitiesIfAbsent(parent, names, false), d -> d.loadJoinEntitiesIfAbsent(parent, names)),
                call("sequential batch load missing", d -> d.loadJoinEntitiesIfAbsent(parents, names, false), d -> d.loadJoinEntitiesIfAbsent(parents, names)),
                call("sequential load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parent, false), d -> d.loadAllJoinEntitiesIfAbsent(parent)),
                call("sequential batch load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parents, false), d -> d.loadAllJoinEntitiesIfAbsent(parents)),
                call("delete by type", d -> d.deleteJoinEntities(parent, Child.class), d -> d.deleteJoinEntities(parent, "children")),
                call("batch delete by type", d -> d.deleteJoinEntities(parents, Child.class), d -> d.deleteJoinEntities(parents, "children")),
                call("delete by name", d -> d.deleteJoinEntities(parent, names), d -> d.deleteJoinEntities(parent, "children")),
                call("batch delete by name", d -> d.deleteJoinEntities(parents, names), d -> d.deleteJoinEntities(parents, "children")));
    }

    private static Stream<Arguments> queries() {
        final Condition filter = Filters.eq("id", 3L);
        final List<Long> ids = List.of(3L, 7L);
        final List<Class<?>> classes = List.of(Child.class, Child.class);
        final List<String> selection = List.of("label");
        // The requested label alone cannot identify a parent for the child lookup.
        final List<String> columns = List.of("label", "id");
        final Consumer<ParentDao> first = d -> d.findFirst(columns, filter);
        final Consumer<ParentDao> only = d -> d.findOnlyOne(columns, filter);
        final Consumer<ParentDao> list = d -> d.list(columns, filter);
        final Consumer<ParentDao> byId = d -> d.getOrNull(3L, columns);
        final Consumer<ParentDao> batch = d -> d.batchGet(ids, columns, 1);

        return Stream.of(call("findFirst by type", d -> d.findFirst(selection, Child.class, filter), first),
                call("findFirst by types", d -> d.findFirst(selection, classes, filter), first),
                call("findFirst with all joins", d -> d.findFirst(selection, true, filter), first),
                call("findOnlyOne by type", d -> d.findOnlyOne(selection, Child.class, filter), only),
                call("findOnlyOne by types", d -> d.findOnlyOne(selection, classes, filter), only),
                call("findOnlyOne with all joins", d -> d.findOnlyOne(selection, true, filter), only),
                call("list by type", d -> d.list(selection, Child.class, filter), list), call("list by types", d -> d.list(selection, classes, filter), list),
                call("list with all joins", d -> d.list(selection, true, filter), list), call("get by type", d -> d.get(3L, Child.class), d -> d.getOrNull(3L)),
                call("get with all joins", d -> d.get(3L, true), d -> d.getOrNull(3L)),
                call("projected get by type", d -> d.get(3L, selection, Child.class), byId),
                call("projected get by types", d -> d.get(3L, selection, classes), byId),
                call("projected get with all joins", d -> d.get(3L, selection, true), byId),
                call("batchGet by type", d -> d.batchGet(ids, selection, Child.class, 1), batch),
                call("batchGet by types", d -> d.batchGet(ids, selection, classes, 1), batch),
                call("batchGet with all joins", d -> d.batchGet(ids, selection, true, 1), batch));
    }

    private static Arguments call(final String description, final Consumer<ParentDao> operation, final Consumer<ParentDao> delegate) {
        return Arguments.of(description, operation, delegate);
    }

    private interface ParentDao extends UncheckedCrudDao<Parent, Long, ParentDao>, UncheckedCrudJoinEntityHelper<Parent, Long, ParentDao> {
    }

    @Data
    public static class Parent {
        @Id
        private long id;
        private String label;
        @JoinedBy("id=parentId")
        private List<Child> children;
    }

    @Data
    public static class Child {
        @Id
        private long id;
        private long parentId;
    }
}
