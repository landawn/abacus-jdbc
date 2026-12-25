package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;

@Tag("base-test")
class JoinTaskObserverFailureTest {

    private final CheckedDao dao = mock(CheckedDao.class);
    private final DataSource source = mock(DataSource.class);
    private final JoinTasks.TransactionState outsideTransaction = new JoinTasks.TransactionState(dao, source, false);

    @Test
    void successfulDeletesReportTheTotalBeforePropagatingAnObserverFailure() {
        final SQLException refresh = new SQLException("cache refresh failed");
        final List<String> properties = List.of("orders", "addresses");
        final SQLException thrown = assertThrows(SQLException.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            assertEquals(properties, names);
            assertEquals(5, count);
            assertSame(source, route);
            assertNull(DaoUtil.pinnedDataSource(dao));
            throw refresh;
        }, () -> JoinTasks.delete(dao, outsideTransaction, properties, Runnable::run, name -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            return name.equals("orders") ? 3 : 2;
        })));

        assertSame(refresh, thrown);
        assertEquals(0, refresh.getSuppressed().length);
    }

    @Test
    void rejectionAfterInlineDeleteReportsOnlyTheSubmittedNamesAndKeepsTheRejectionPrimary() {
        final RejectedExecutionException rejection = new RejectedExecutionException("executor shut down");
        final SQLException refresh = new SQLException("cache refresh failed");
        final List<String> deleted = new ArrayList<>();
        // execute() can fail after the JDBC work committed and before it returned a future.
        final Executor executor = command -> {
            command.run();
            throw rejection;
        };

        final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
                    assertEquals(List.of("orders"), names);
                    assertNull(count);
                    assertSame(source, route);
                    throw refresh;
                }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders", "addresses"), executor, name -> {
                    deleted.add(name);
                    return 1;
                })));

        assertEquals(List.of("orders"), deleted);
        assertSame(rejection, thrown);
        assertArrayEquals(new Throwable[] { refresh }, thrown.getSuppressed());
    }

    @Test
    void fatalObserverFailureKeepsTheSqlFailureAsSuppressed() {
        final SQLException delete = new SQLException("delete failed");
        final InternalError fatal = new InternalError("fatal cache failure");

        final InternalError thrown = assertThrows(InternalError.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            assertNull(count);
            throw fatal;
        }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders"), Runnable::run, name -> {
            throw delete;
        })));

        assertSame(fatal, thrown);
        assertArrayEquals(new Throwable[] { delete }, thrown.getSuppressed());
    }

    @Test
    void fatalDeleteFailureRemainsPrimaryIfTheObserverAlsoFailsFatally() {
        final InternalError delete = new InternalError("fatal delete failure");
        final InternalError refresh = new InternalError("fatal cache failure");

        final InternalError thrown = assertThrows(InternalError.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            throw refresh;
        }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders"), Runnable::run, name -> {
            throw delete;
        })));

        assertSame(delete, thrown);
        assertArrayEquals(new Throwable[] { refresh }, thrown.getSuppressed());
    }

    @ParameterizedTest(name = "unchecked = {0}")
    @ValueSource(booleans = { false, true })
    void inlineLoadPreservesTheSqlContractAndStopsOnTheFirstFailure(final boolean unchecked) {
        final JoinEntityHelper<Object, ?> helper = unchecked ? mock(UncheckedJoinDao.class) : dao;
        final Executor executor = mock(Executor.class);
        final SQLException failure = new SQLException("load failed");
        final List<String> attempted = new ArrayList<>();

        // With no route to probe, submitting to a worker might escape a caller's transaction.
        final Exception thrown = assertThrows(Exception.class, () -> JoinTasks.load(helper, List.of("orders", "addresses"), executor, name -> {
            attempted.add(name);
            throw failure;
        }));

        assertEquals(unchecked ? UncheckedSQLException.class : SQLException.class, thrown.getClass());
        assertSame(failure, unchecked ? thrown.getCause() : thrown);
        assertEquals(List.of("orders"), attempted);
        verifyNoInteractions(executor);
    }

    @Test
    void helperWithoutACompanionDaoCanCallItsOwnParentReader() throws SQLException {
        final StandaloneHelper helper = mock(StandaloneHelper.class);
        assertNull(JoinTasks.transactionState(helper).dataSource());
        assertEquals("row", JoinTasks.callPinned(helper, () -> "row"));
        JoinTasks.runPinned(helper, () -> assertNull(DaoUtil.pinnedDataSource(dao)));
        JoinTasks.load(helper, List.of("orders"), command -> fail("no route available for a worker"), name -> assertEquals("orders", name));
    }

    private interface CheckedDao extends Dao<Object, CheckedDao>, JoinEntityHelper<Object, CheckedDao> {
    }

    private interface UncheckedJoinDao extends UncheckedDao<Object, UncheckedJoinDao>, UncheckedJoinEntityHelper<Object, UncheckedJoinDao> {
    }

    private interface StandaloneHelper extends ReadOnlyJoinEntityHelper<Object, CheckedDao> {
    }
}
