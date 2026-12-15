package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.Propagation;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.stream.Stream;

/**
 * Joined streams retain the requested associations and any source already selected by the caller.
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

    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

    @Table(name = "stream_parent")
    public static final class Parent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<Child> children;
    }

    @Table(name = "stream_child")
    public static final class Child {
        @Id
        public long id;
        public long parentId;
    }

    public interface RoutedDao extends Dao<Parent, RoutedDao>, JoinEntityHelper<Parent, RoutedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }

        @Override
        @Transactional(propagation = Propagation.MANDATORY)
        Stream<Parent> stream(Collection<String> names, boolean all, Condition condition);
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "id > 0", "id > 0 // note\n AND id < 3" })
    void mandatoryStreamUsesTheTransactionRouteForParentAndChildren(final String sql) throws SQLException {
        final JdbcDataSource first = new JdbcDataSource();
        final JdbcDataSource second = new JdbcDataSource();
        first.setURL("jdbc:h2:mem:join_stream_a_" + System.nanoTime());
        second.setURL("jdbc:h2:mem:join_stream_b_" + System.nanoTime());
        final AtomicInteger calls = new AtomicInteger();
        try (var a = first.getConnection();
             var b = second.getConnection()) {
            for (final var connection : List.of(a, b)) {
                JdbcUtil.executeUpdate(connection, "CREATE TABLE stream_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(connection, "CREATE TABLE stream_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
            }
            JdbcUtil.executeUpdate(b, "INSERT INTO stream_parent VALUES (2)");
            JdbcUtil.executeUpdate(b, "INSERT INTO stream_child VALUES (20, 2)");
            final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);
            try (var transaction = JdbcUtil.beginTransaction(first)) {
                // These rows are visible only through the connection verified by MANDATORY.
                JdbcUtil.executeUpdate(first, "INSERT INTO stream_parent VALUES (1)");
                JdbcUtil.executeUpdate(first, "INSERT INTO stream_child VALUES (10, 1)");
                try (var stream = dao.stream(null, true, Filters.expr(sql))) {
                    assertEquals(1, calls.get());
                    assertNull(DaoUtil.pinnedDataSource(dao));
                    final Parent row = stream.onEach(parent -> assertNull(DaoUtil.pinnedDataSource(dao))).first().get();
                    assertEquals(1L, row.id);
                    assertEquals(10L, row.children.getFirst().id);
                    assertEquals(1, calls.get());
                }
            }
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void creationPinOverridesConsumerPinOnlyDuringJoinedReads(final boolean fail) throws SQLException {
        final User user = new User();
        final CheckedUserDao dao = checkedDao(user);
        final DataSource selected = Mockito.mock(DataSource.class);
        final DataSource consumer = Mockito.mock(DataSource.class);
        final SQLException failure = new SQLException("load failed");
        doAnswer(call -> {
            assertSame(selected, DaoUtil.pinnedDataSource(dao));
            return Stream.of(user).onEach(row -> assertSame(selected, DaoUtil.pinnedDataSource(dao)));
        }).when(dao).stream((Collection<String>) null, COND);
        doAnswer(call -> {
            assertSame(selected, DaoUtil.pinnedDataSource(dao));
            if (fail) {
                throw failure;
            }
            return null;
        }).when(dao).loadJoinEntities(ArgumentMatchers.<Collection<User>> any(), eq(String.class));

        try (Stream<User> stream = DaoUtil.withPinnedDataSource(dao, selected, () -> dao.stream(null, String.class, COND))) {
            assertNull(DaoUtil.pinnedDataSource(dao));
            DaoUtil.withPinnedDataSource(dao, consumer, () -> {
                if (fail) {
                    assertSame(failure, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
                } else {
                    assertEquals(List.of(user), stream.onEach(row -> assertSame(consumer, DaoUtil.pinnedDataSource(dao))).toList());
                }
                assertSame(consumer, DaoUtil.pinnedDataSource(dao));
                return null;
            });
        }
        verify(dao, never()).dataSource();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void unpinnedStreamPicksUpTheRouteAtTraversal() throws SQLException {
        final User user = new User();
        final CheckedUserDao dao = checkedDao(user);
        final DataSource source = Mockito.mock(DataSource.class);
        doAnswer(call -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            return Stream.of(user);
        }).when(dao).stream((Collection<String>) null, COND);
        try (Stream<User> stream = dao.stream(null, List.of(String.class), COND)) {
            verify(dao, never()).stream((Collection<String>) null, COND);
            assertEquals(List.of(user), DaoUtil.withPinnedDataSource(dao, source, stream::toList));
        }
        verify(dao, never()).dataSource();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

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
