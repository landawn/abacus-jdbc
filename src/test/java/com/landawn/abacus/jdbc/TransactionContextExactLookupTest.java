package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.SqlTransaction.CreatedBy;

/**
 * The thread's transaction registry is consulted by an exact lookup of the thread's own key: a
 * {@code ConcurrentHashMap.isEmpty()} shortcut could read the map as empty while the current thread's transaction was
 * registered (its counter cells are summed without a snapshot), which hid an open transaction, kept
 * {@code callOutsideTransaction} from suspending it (and then rolled it back as left open), or missed a leaked one. That
 * interleaving depends on which counter cells concurrent writers hash to and cannot be forced from a test; the tests pin
 * the exact behaviour, the last one also under concurrent registry churn on other threads.
 */
public class TransactionContextExactLookupTest extends TestBase {

    private static DataSource dataSource() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class, Mockito.withSettings().stubOnly());
        when(ds.getConnection()).thenAnswer(invocation -> connection());
        return ds;
    }

    private static Connection connection() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class, Mockito.withSettings().stubOnly());
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        return conn;
    }

    private static TransactionContext registered(final DataSource ds) {
        return TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL);
    }

    @Test
    public void testGetTransactionFindsOpenTransaction() throws Exception {
        final DataSource ds = dataSource();

        assertNull(registered(ds));

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext current = registered(ds);
            assertNotNull(current);
            assertSame(tran.connection(), current.connection());
            assertTrue(current.toString().startsWith("TransactionContext={id="));
            assertNull(registered(dataSource()));
        } finally {
            tran.rollbackIfNotCommitted();
        }

        assertNull(registered(ds));
    }

    @Test
    void outsideCallbackUnlinksARegistrationEvenWhenItHasNoOpenScope() throws SQLException {
        final DataSource ds = dataSource();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            final TransactionContext incomplete = new TransactionContext(ds, connection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            try {
                final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                    assertNull(TransactionContext.putTransaction(incomplete));
                    assertEquals(0, incomplete.depth());
                }));

                assertTrue(failure.getMessage().contains("JdbcUtil.runOutsideTransaction"), failure::getMessage);
                assertSame(outer.context(), registered(ds));
                outer.commit();
            } finally {
                incomplete.complete(null);
            }
        }
        assertNull(registered(ds));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void outsideCallbackCleansUpAllShadowedRegistrationsAndReportsRollbackFailuresInOrder(final boolean oldestFails) throws SQLException {
        final DataSource ds = dataSource();
        final var middleFailure = new IllegalStateException("middle rollback");
        final var oldestFailure = new IllegalStateException("oldest rollback");

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds);
             SqlTransaction oldest = detachedScope(ds);
             SqlTransaction middle = detachedScope(ds);
             SqlTransaction newest = detachedScope(ds)) {
            Mockito.doThrow(middleFailure).when(middle.connection()).rollback();
            if (oldestFails) {
                Mockito.doThrow(oldestFailure).when(oldest.connection()).rollback();
            }

            final var leak = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                assertNull(TransactionContext.putTransaction(oldest.context()));
                assertSame(oldest.context(), TransactionContext.putTransaction(middle.context()));
                assertSame(middle.context(), TransactionContext.putTransaction(newest.context()));
            }));

            assertTrue(leak.getMessage().contains("could not be rolled back"), leak::getMessage);
            assertEquals(oldestFails ? List.of(middleFailure, oldestFailure) : List.of(middleFailure), List.of(leak.getSuppressed()));
            assertEquals(SqlTransaction.Status.ROLLED_BACK, newest.status());
            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, middle.status());
            assertEquals(oldestFails ? SqlTransaction.Status.FAILED_ROLLBACK : SqlTransaction.Status.ROLLED_BACK, oldest.status());
            assertSame(outer.context(), registered(ds));
            outer.commit();
        }
        assertNull(registered(ds));
    }

    private static SqlTransaction detachedScope(final DataSource ds) throws SQLException {
        return new TransactionContext(ds, connection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false).enterScope(IsolationLevel.DEFAULT);
    }

    @Test
    void closingTheHeadSkipsARegistrationThatNeverOpenedAScope() throws SQLException {
        final DataSource ds = dataSource();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            final TransactionContext incomplete = new TransactionContext(ds, connection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            final TransactionContext head = new TransactionContext(ds, connection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            try (SqlTransaction current = head.enterScope(IsolationLevel.DEFAULT)) {
                assertSame(outer.context(), TransactionContext.putTransaction(incomplete));
                assertSame(incomplete, TransactionContext.putTransaction(head));
                assertSame(head, registered(ds));
                current.commit();
            } finally {
                incomplete.complete(null);
            }
            assertSame(outer.context(), registered(ds));
            outer.commit();
        }
        assertNull(registered(ds));
    }

    @Test
    void committingAnotherContextsScopeLeavesBothTransactionsOpen() throws SQLException {
        final DataSource a = dataSource();
        final DataSource b = dataSource();
        try (SqlTransaction first = JdbcUtil.beginTransaction(a);
             SqlTransaction second = JdbcUtil.beginTransaction(b)) {
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> first.context().commit(second));
            assertTrue(failure.getMessage().contains("scope is not open"), failure::getMessage);
            assertSame(first.context(), registered(a));
            assertSame(second.context(), registered(b));
            first.commit();
            second.commit();
        }
        assertNull(registered(a));
        assertNull(registered(b));
    }

    @Test
    public void testCallOutsideTransactionSuspendsAndRestoresOpenTransaction() throws Exception {
        final DataSource ds = dataSource();
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext before = registered(ds);

            assertEquals("outside", JdbcUtil.callOutsideTransaction(ds, () -> {
                assertNull(registered(ds));
                return "outside";
            }));

            assertSame(before, registered(ds));
            assertTrue(tran.isActive());
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testCallOutsideTransactionRollsBackLeakedTransactionAndRestoresOuter() throws Exception {
        final DataSource ds = dataSource();
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        final AtomicReference<SqlTransaction> leaked = new AtomicReference<>();

        try {
            final TransactionContext before = registered(ds);

            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> JdbcUtil.runOutsideTransaction(ds, () -> leaked.set(JdbcUtil.beginTransaction(ds))));

            assertTrue(e.getMessage().contains("JdbcUtil.runOutsideTransaction"), e.getMessage());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, leaked.get().status());
            assertSame(before, registered(ds));
            assertTrue(outer.isActive());
        } finally {
            outer.rollbackIfNotCommitted();
        }

        assertNull(registered(ds));
    }

    @Test
    public void testCallOutsideTransactionDetectsLeakWithoutTransactionOnEntry() throws Exception {
        final DataSource ds = dataSource();
        final AtomicReference<SqlTransaction> leaked = new AtomicReference<>();

        assertThrows(IllegalStateException.class, () -> JdbcUtil.callOutsideTransaction(ds, () -> {
            leaked.set(JdbcUtil.beginTransaction(ds));
            return null;
        }));

        assertEquals(SqlTransaction.Status.ROLLED_BACK, leaked.get().status());
        assertNull(registered(ds));
    }

    @Test
    public void testExactLookupUnderConcurrentRegistryChurn() throws Exception {
        final DataSource ds = dataSource();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> churnFailure = new AtomicReference<>();
        final List<Thread> churners = new ArrayList<>();

        for (int i = 0; i < 2; i++) {
            final DataSource other = dataSource();
            final Thread t = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        JdbcUtil.beginTransaction(other).commit();
                    }
                } catch (final Throwable e) {
                    churnFailure.set(e);
                }
            }, "registry-churn-" + i);

            t.setDaemon(true);
            churners.add(t);
            t.start();
        }

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext own = registered(ds);
            assertNotNull(own);

            final long deadline = System.nanoTime() + 500_000_000L;

            for (int i = 0; System.nanoTime() < deadline || i < 1_000; i++) {
                assertSame(own, registered(ds));

                JdbcUtil.runOutsideTransaction(ds, () -> assertNull(registered(ds)));

                assertSame(own, registered(ds));
            }

            assertTrue(tran.isActive());
        } finally {
            stop.set(true);

            for (final Thread t : churners) {
                t.join(10_000);
            }

            tran.rollbackIfNotCommitted();
        }

        assertNull(churnFailure.get());
        assertNull(registered(ds));
    }
}
