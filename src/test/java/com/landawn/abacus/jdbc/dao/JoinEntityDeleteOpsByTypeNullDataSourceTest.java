package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JoinInfo;

/**
 * The by-type ({@code Class}) and {@code deleteAllJoinEntities} overloads reach the shared transaction through other
 * routes than the {@code Collection<String>} overloads: with more than one join property and a DAO whose
 * {@code dataSource()} returns {@code null}, they must also fail with {@link IllegalStateException} before any DELETE.
 */
class JoinEntityDeleteOpsByTypeNullDataSourceTest extends TestBase {

    private static final List<String> PROPERTIES = List.of("orders", "addresses");

    @ParameterizedTest(name = "unchecked={0}, call={1}")
    @CsvSource({ "false, byType", "false, byTypeCollection", "false, all", "false, allParallel", "false, allExecutor", "false, allCollection",
            "false, allCollectionParallel", "false, allCollectionExecutor", "false, namesParallel", "false, namesCollectionParallel", "true, byType",
            "true, byTypeCollection", "true, all", "true, allParallel", "true, allExecutor", "true, allCollection", "true, allCollectionParallel",
            "true, allCollectionExecutor", "true, namesParallel", "true, namesCollectionParallel" })
    @SuppressWarnings({ "unchecked", "deprecation" })
    void multiPropertyDeleteFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked, final String call) throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        final Executor executor = Runnable::run;
        doReturn(null).when((DaoBase<Parent, ?>) dao).dataSource();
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

    @ParameterizedTest(name = "unchecked={0}")
    @CsvSource({ "false", "true" })
    @SuppressWarnings({ "unchecked", "deprecation" })
    void singlePropertyOfTypeRunsWithoutTransactionWhenDaoHasNoDataSource(final boolean unchecked) throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(null).when((DaoBase<Parent, ?>) dao).dataSource();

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

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }
}
