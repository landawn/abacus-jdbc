package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

/**
 * Pins how {@code loadJoinEntitiesIfAbsent} resolves a property name (against the DAO's entity class, exact name only),
 * and that the {@code findFirst}/{@code findOnlyOne}/{@code list} overloads taking several join entity classes hand the
 * de-duplicated classes to the source-selection augmentation, as {@code stream} does.
 */
public class JoinEntityReadOpsPropNameResolutionTest extends TestBase {

    interface CheckedUserDao extends Dao<BaseUser, CheckedUserDao>, JoinEntityHelper<BaseUser, CheckedUserDao> {
    }

    interface UncheckedUserDao extends UncheckedDao<BaseUser, UncheckedUserDao>, UncheckedJoinEntityHelper<BaseUser, UncheckedUserDao> {
    }

    public static class BaseUser {
        private int id;
        private Object orders;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public Object getOrders() {
            return orders;
        }

        public void setOrders(final Object orders) {
            this.orders = orders;
        }
    }

    public static class SubUser extends BaseUser {
        private Object subOnly;

        public Object getSubOnly() {
            return subOnly;
        }

        public void setSubOnly(final Object subOnly) {
            this.subOnly = subOnly;
        }
    }

    private static CheckedUserDao checkedDao() {
        final CheckedUserDao dao = Mockito.mock(CheckedUserDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(BaseUser.class).when(dao).targetEntityClass();
        return dao;
    }

    private static UncheckedUserDao uncheckedDao() {
        final UncheckedUserDao dao = Mockito.mock(UncheckedUserDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(BaseUser.class).when(dao).targetEntityClass();
        return dao;
    }

    private static void assertRejectedAsNotInDaoEntityClass(final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
        assertTrue(e.getMessage().contains("subOnly") && e.getMessage().contains(BaseUser.class.getSimpleName()), e.getMessage());
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_SubclassOnlyPropertyRejected_Checked() throws SQLException {
        final CheckedUserDao dao = checkedDao();

        // Absent (null) and present values: the name is resolved against BaseUser, the DAO's entity class, not the runtime SubUser.
        for (final Object subOnlyValue : new Object[] { null, "loaded" }) {
            final SubUser sub = new SubUser();
            sub.setSubOnly(subOnlyValue);

            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), Runnable::run));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), Runnable::run));
        }

        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), "subOnly"));
        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of("subOnly")));

        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_SubclassOnlyPropertyRejected_Unchecked() {
        final UncheckedUserDao dao = uncheckedDao();

        for (final Object subOnlyValue : new Object[] { null, "loaded" }) {
            final SubUser sub = new SubUser();
            sub.setSubOnly(subOnlyValue);

            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), Runnable::run));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), Runnable::run));
        }

        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), "subOnly"));
        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of("subOnly")));

        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_SubclassInstanceWithDaoEntityProperty_LoadsOnlyWhenAbsent() throws SQLException {
        final CheckedUserDao dao = checkedDao();
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), eq("orders"), ArgumentMatchers.any());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), eq("orders"), ArgumentMatchers.any());

        final SubUser absent = new SubUser();
        final SubUser present = new SubUser();
        present.setOrders("loaded");

        dao.loadJoinEntitiesIfAbsent(absent, "orders");
        dao.loadJoinEntitiesIfAbsent(present, "orders");
        dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(absent, present), "orders");

        verify(dao, times(1)).loadJoinEntities(absent, "orders", null);
        verify(dao, never()).loadJoinEntities(present, "orders", null);
        verify(dao, times(1)).loadJoinEntities(List.of(absent), "orders", null);

        final UncheckedUserDao unchecked = uncheckedDao();
        doNothing().when(unchecked).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), eq("orders"), ArgumentMatchers.any());
        doNothing().when(unchecked).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), eq("orders"), ArgumentMatchers.any());

        unchecked.loadJoinEntitiesIfAbsent(absent, "orders");
        unchecked.loadJoinEntitiesIfAbsent(present, "orders");
        unchecked.loadJoinEntitiesIfAbsent(List.<BaseUser> of(absent, present), "orders");

        verify(unchecked, times(1)).loadJoinEntities(absent, "orders", null);
        verify(unchecked, never()).loadJoinEntities(present, "orders", null);
        verify(unchecked, times(1)).loadJoinEntities(List.of(absent), "orders", null);
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_NonCanonicalNameRejectedByEveryOverload() {
        final CheckedUserDao checked = checkedDao();
        final UncheckedUserDao unchecked = uncheckedDao();
        final BaseUser user = new BaseUser();

        for (final String nonCanonical : List.of("ORDERS", "Orders", "_orders")) {
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(user, nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(List.of(user), nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(user, List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(List.of(user), List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical)));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical), Runnable::run));

            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(user, nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(List.of(user), nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(user, List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(List.of(user), List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical)));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical), Runnable::run));
        }
    }

    private static boolean isDeduplicated(final Collection<Class<?>> classes) {
        return classes instanceof Set && classes.size() == 1 && classes.contains(String.class);
    }

    @Test
    public void testFindAndListWithDuplicateJoinEntityClasses_AugmentSelectionWithDeduplicatedClasses_Checked() throws SQLException {
        final CheckedUserDao dao = checkedDao();
        final Condition cond = Mockito.mock(Condition.class);
        final BaseUser user = new BaseUser();
        final List<Class<?>> duplicates = List.of(String.class, String.class);

        doReturn(Optional.of(user)).when(dao).findFirst((Collection<String>) null, cond);
        doReturn(Optional.of(user)).when(dao).findOnlyOne((Collection<String>) null, cond);
        doReturn(List.of(user)).when(dao).list((Collection<String>) null, cond);
        doNothing().when(dao).loadJoinEntities(user, String.class);
        doNothing().when(dao).loadJoinEntities(List.of(user), String.class);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class, Mockito.CALLS_REAL_METHODS)) {
            assertSame(user, dao.findFirst(null, duplicates, cond).get());
            assertSame(user, dao.findOnlyOne(null, duplicates, cond).get());
            assertEquals(List.of(user), dao.list(null, duplicates, cond));

            daoUtil.verify(() -> DaoUtil.includeSourceJoinPropNames(eq(dao), isNull(),
                    ArgumentMatchers.<Collection<Class<?>>> argThat(JoinEntityReadOpsPropNameResolutionTest::isDeduplicated)), times(3));
        }

        verify(dao, times(2)).loadJoinEntities(user, String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
    }

    @Test
    public void testFindAndListWithDuplicateJoinEntityClasses_AugmentSelectionWithDeduplicatedClasses_Unchecked() {
        final UncheckedUserDao dao = uncheckedDao();
        final Condition cond = Mockito.mock(Condition.class);
        final BaseUser user = new BaseUser();
        final List<Class<?>> duplicates = List.of(String.class, String.class);

        doReturn(Optional.of(user)).when(dao).findFirst((Collection<String>) null, cond);
        doReturn(Optional.of(user)).when(dao).findOnlyOne((Collection<String>) null, cond);
        doReturn(List.of(user)).when(dao).list((Collection<String>) null, cond);
        doNothing().when(dao).loadJoinEntities(user, String.class);
        doNothing().when(dao).loadJoinEntities(List.of(user), String.class);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class, Mockito.CALLS_REAL_METHODS)) {
            assertSame(user, dao.findFirst(null, duplicates, cond).get());
            assertSame(user, dao.findOnlyOne(null, duplicates, cond).get());
            assertEquals(List.of(user), dao.list(null, duplicates, cond));

            daoUtil.verify(() -> DaoUtil.includeSourceJoinPropNames(eq(dao), isNull(),
                    ArgumentMatchers.<Collection<Class<?>>> argThat(JoinEntityReadOpsPropNameResolutionTest::isDeduplicated)), times(3));
        }

        verify(dao, times(2)).loadJoinEntities(user, String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
    }
}
