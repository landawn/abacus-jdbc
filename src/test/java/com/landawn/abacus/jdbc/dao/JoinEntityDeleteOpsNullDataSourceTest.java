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

import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JoinInfo;

/**
 * A DAO whose {@code dataSource()} returns {@code null} (a custom or delegating implementation, supported by
 * {@code DaoUtil.callPinned}) cannot open the transaction that the deletes of several join properties are documented
 * to share: they must fail before any DELETE rather than silently run one by one. A single property needs no
 * transaction and still runs.
 */
class JoinEntityDeleteOpsNullDataSourceTest extends TestBase {

    @ParameterizedTest(name = "unchecked={0}, collection={1}, executor={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    @SuppressWarnings({ "unchecked", "deprecation" })
    void multiPropertyDeleteFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked, final boolean collection, final boolean useExecutor)
            throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDao(unchecked);

        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent, new Parent());
        final List<String> properties = List.of("orders", "addresses");
        final Executor executor = Runnable::run;

        doReturn(2).when(dao).deleteJoinEntities(any(Parent.class), anyString());
        doReturn(2).when(dao).deleteJoinEntities(anyCollection(), anyString());

        // This mocked DAO has no join metadata; the name and key checks see none.
        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
                if (collection) {
                    if (useExecutor) {
                        dao.deleteJoinEntities(parents, properties, executor);
                    } else {
                        dao.deleteJoinEntities(parents, properties);
                    }
                } else if (useExecutor) {
                    dao.deleteJoinEntities(parent, properties, executor);
                } else {
                    dao.deleteJoinEntities(parent, properties);
                }
            });
            assertTrue(e.getMessage().contains("dataSource()"), e.getMessage());
        }

        verify(dao, never()).deleteJoinEntities(any(Parent.class), anyString());
        verify(dao, never()).deleteJoinEntities(anyCollection(), anyString());
    }

    @ParameterizedTest(name = "unchecked={0}, collection={1}, executor={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    @SuppressWarnings({ "unchecked", "deprecation" })
    void singlePropertyDeleteRunsWithoutTransactionWhenDaoHasNoDataSource(final boolean unchecked, final boolean collection, final boolean useExecutor)
            throws Exception {
        final JoinEntityDeleteOps<Parent, ?> dao = newDao(unchecked);

        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent, new Parent());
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

    @SuppressWarnings("unchecked")
    private static JoinEntityDeleteOps<Parent, ?> newDao(final boolean unchecked) {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        doReturn(null).when((DaoBase<Parent, ?>) dao).dataSource();
        return dao;
    }

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }
}
