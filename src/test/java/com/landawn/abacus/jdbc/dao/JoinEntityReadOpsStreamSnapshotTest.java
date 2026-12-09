package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.stream.Stream;

/**
 * The lazy {@code stream(sourceSelectPropNames, joinEntityClasses, cond)} copies the join entity classes when it is
 * called: a collection the caller changes before the stream is consumed does not change which join entities are loaded.
 */
class JoinEntityReadOpsStreamSnapshotTest extends TestBase {

    interface CheckedUserDao extends Dao<User, CheckedUserDao>, JoinEntityHelper<User, CheckedUserDao> {
    }

    interface UncheckedUserDao extends UncheckedDao<User, UncheckedUserDao>, UncheckedJoinEntityHelper<User, UncheckedUserDao> {
    }

    public static class User {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    private static final Condition COND = Mockito.mock(Condition.class);

    private static CheckedUserDao checkedDao(final User user) throws SQLException {
        final CheckedUserDao dao = Mockito.mock(CheckedUserDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(User.class).when(dao).targetEntityClass();
        doReturn(Stream.of(user)).when(dao).stream((Collection<String>) null, COND);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), ArgumentMatchers.<Class<?>> any());
        return dao;
    }

    private static UncheckedUserDao uncheckedDao(final User user) {
        final UncheckedUserDao dao = Mockito.mock(UncheckedUserDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(User.class).when(dao).targetEntityClass();
        doReturn(Stream.of(user)).when(dao).stream((Collection<String>) null, COND);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), ArgumentMatchers.<Class<?>> any());
        return dao;
    }

    // A single-element list was captured as it is: clearing it loaded nothing.
    @Test
    void checked_clearingASingleElementListAfterStreamReturned_stillLoadsTheRequestedClass() throws SQLException {
        final User user = new User();
        final CheckedUserDao dao = checkedDao(user);
        final List<Class<?>> classes = new ArrayList<>(List.of(String.class));

        try (Stream<User> stream = dao.stream(null, classes, COND)) {
            classes.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
    }

    // A Set was captured as it is: a class added later was loaded too, a removed one was not.
    @Test
    void checked_changingASetAfterStreamReturned_doesNotChangeTheLoadedClasses() throws SQLException {
        final User user = new User();
        final CheckedUserDao dao = checkedDao(user);
        final Set<Class<?>> classes = new LinkedHashSet<>(List.of(String.class, Long.class));

        try (Stream<User> stream = dao.stream(null, classes, COND)) {
            classes.remove(Long.class);
            classes.add(Integer.class);
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), Long.class);
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), eq(Integer.class));
    }

    // Duplicates are still loaded once.
    @Test
    void checked_duplicateClassesAreLoadedOnce() throws SQLException {
        final User user = new User();
        final CheckedUserDao dao = checkedDao(user);
        final List<Class<?>> classes = new ArrayList<>(List.of(String.class, Long.class, String.class));

        try (Stream<User> stream = dao.stream(null, classes, COND)) {
            classes.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), Long.class);
        verify(dao, times(2)).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), ArgumentMatchers.<Class<?>> any());
    }

    @Test
    void unchecked_changingTheCollectionAfterStreamReturned_doesNotChangeTheLoadedClasses() {
        final User user = new User();
        final UncheckedUserDao dao = uncheckedDao(user);
        final List<Class<?>> single = new ArrayList<>(List.of(String.class));

        try (Stream<User> stream = dao.stream(null, single, COND)) {
            single.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);

        final User other = new User();
        final UncheckedUserDao setDao = uncheckedDao(other);
        final Set<Class<?>> set = new LinkedHashSet<>(List.of(String.class));

        try (Stream<User> stream = setDao.stream(null, set, COND)) {
            set.add(Integer.class);
            assertEquals(List.of(other), stream.toList());
        }

        verify(setDao, times(1)).loadJoinEntities(List.of(other), String.class);
        verify(setDao, never()).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), eq(Integer.class));
    }
}
