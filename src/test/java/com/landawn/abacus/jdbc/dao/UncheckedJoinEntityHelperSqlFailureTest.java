package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;

import lombok.Data;

@Tag("base-test")
@SuppressWarnings("deprecation")
class UncheckedJoinEntityHelperSqlFailureTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("delegations")
    void checkedFailureFromDelegate_isWrappedExactlyOnce(final String description, final Consumer<ParentDao> operation, final Consumer<ParentDao> delegate) {
        final ParentDao dao = parentDao();
        final SQLException failure = new SQLException("join failed", "40001");
        // Model a DAO extension that propagates a checked exception through a narrowed throws clause.
        delegate.accept(doAnswer(invocation -> {
            throw failure;
        }).when(dao));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> operation.accept(dao)).getCause());
        delegate.accept(verify(dao));
    }

    @Test
    void loadJoinEntitiesIfAbsent_duplicateNames_loadsOneMissingPropertyOnce() {
        final ParentDao dao = parentDao();
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final List<String> duplicate = List.of("children", "children");
        doNothing().when(dao).loadJoinEntitiesIfAbsent(parent, "children");
        doNothing().when(dao).loadJoinEntitiesIfAbsent(parents, "children");

        dao.loadJoinEntitiesIfAbsent(parent, duplicate);
        dao.loadJoinEntitiesIfAbsent(parents, duplicate);

        verify(dao).loadJoinEntitiesIfAbsent(parent, "children");
        verify(dao).loadJoinEntitiesIfAbsent(parents, "children");
        verify(dao, never()).dataSource();
    }

    @Test
    void loadJoinEntitiesIfAbsent_existingEmptyCollection_skipsLookupAndSubmission() {
        final ParentDao dao = parentDao();
        final Parent parent = new Parent();
        parent.setChildren(List.of());
        final Executor executor = mock(Executor.class);
        dao.loadJoinEntitiesIfAbsent(parent, List.of("children"), executor);
        dao.loadJoinEntitiesIfAbsent(Set.of(parent), "children", null);

        verify(dao, never()).dataSource();
        verify(dao, never()).loadJoinEntitiesIfAbsent(parent, "children");
        verify(dao, never()).loadJoinEntities(Set.of(parent), "children", null);
        verifyNoInteractions(executor);
    }

    private static ParentDao parentDao() {
        final ParentDao dao = mock(ParentDao.class, CALLS_REAL_METHODS);
        doReturn(Parent.class).when(dao).targetEntityClass();
        doReturn(ParentDao.class).when(dao).targetDaoInterface();
        doReturn("parent").when(dao).targetTableName();
        return dao;
    }

    private static Stream<Arguments> delegations() {
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final Set<String> names = Set.of("children");
        final List<String> selection = List.of("id");
        final Executor executor = Runnable::run;
        return Stream.of(call("load all", d -> d.loadAllJoinEntities(parent), d -> d.loadJoinEntities(parent, names)),
                call("load all with executor", d -> d.loadAllJoinEntities(parent, executor), d -> d.loadJoinEntities(parent, names, executor)),
                call("batch load all", d -> d.loadAllJoinEntities(parents), d -> d.loadJoinEntities(parents, names)),
                call("batch load all with executor", d -> d.loadAllJoinEntities(parents, executor), d -> d.loadJoinEntities(parents, names, executor)),
                call("load missing by type", d -> d.loadJoinEntitiesIfAbsent(parent, Child.class, selection),
                        d -> d.loadJoinEntitiesIfAbsent(parent, "children", selection)),
                call("batch load missing by type", d -> d.loadJoinEntitiesIfAbsent(parents, Child.class, selection),
                        d -> d.loadJoinEntitiesIfAbsent(parents, "children", selection)),
                call("load missing by name", d -> d.loadJoinEntitiesIfAbsent(parent, names), d -> d.loadJoinEntitiesIfAbsent(parent, "children")),
                call("batch load missing by name", d -> d.loadJoinEntitiesIfAbsent(parents, names), d -> d.loadJoinEntitiesIfAbsent(parents, "children")),
                call("resolve route before submission", d -> d.loadJoinEntitiesIfAbsent(parent, names, executor), ParentDao::dataSource),
                call("resolve batch route before submission", d -> d.loadJoinEntitiesIfAbsent(parents, names, executor), ParentDao::dataSource),
                call("load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parent), d -> d.loadJoinEntitiesIfAbsent(parent, names)),
                call("load all missing with executor", d -> d.loadAllJoinEntitiesIfAbsent(parent, executor),
                        d -> d.loadJoinEntitiesIfAbsent(parent, names, executor)),
                call("batch load all missing", d -> d.loadAllJoinEntitiesIfAbsent(parents), d -> d.loadJoinEntitiesIfAbsent(parents, names)),
                call("batch load all missing with executor", d -> d.loadAllJoinEntitiesIfAbsent(parents, executor),
                        d -> d.loadJoinEntitiesIfAbsent(parents, names, executor)),
                call("delete all", d -> d.deleteAllJoinEntities(parent), d -> d.deleteJoinEntities(parent, names)),
                call("delete all with executor", d -> d.deleteAllJoinEntities(parent, executor), d -> d.deleteJoinEntities(parent, names, executor)),
                call("batch delete all", d -> d.deleteAllJoinEntities(parents), d -> d.deleteJoinEntities(parents, names)),
                call("batch delete all with executor", d -> d.deleteAllJoinEntities(parents, executor), d -> d.deleteJoinEntities(parents, names, executor)));
    }

    private static Arguments call(final String description, final Consumer<ParentDao> operation, final Consumer<ParentDao> delegate) {
        return Arguments.of(description, operation, delegate);
    }

    private interface ParentDao extends UncheckedDao<Parent, ParentDao>, UncheckedJoinEntityHelper<Parent, ParentDao> {
    }

    @Data
    public static class Parent {
        @Id
        private long id = 7;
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
