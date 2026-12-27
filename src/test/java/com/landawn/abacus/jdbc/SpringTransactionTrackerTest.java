package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

class SpringTransactionTrackerTest extends TestBase {

    @Table("tracker_nested_row")
    public static class NestedRow {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    interface NestedRowDao extends CrudDao<NestedRow, Long, NestedRowDao> {
        @Override
        default Long generateId() {
            return 77L;
        }
    }

    // ---- register and Registrar ----

    @Test
    void register_validatesEveryManagerBeforeChangingAnyListeners() {
        final ConfigurableTransactionManager manager = mock(ConfigurableTransactionManager.class);

        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register((ConfigurableTransactionManager[]) null));
        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register(manager, null));
        verifyNoInteractions(manager);
    }

    @Test
    void register_putsOneTrackerBeforeTheOtherListeners() {
        final DataSource dataSourceA = mock(DataSource.class);
        final DataSource dataSourceB = mock(DataSource.class);
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSourceA);
        final TransactionExecutionListener other = new TransactionExecutionListener() {
        };
        transactionManager.addListener(other);
        transactionManager.addListener(new SpringTransactionTracker());

        SpringTransactionTracker.register(transactionManager);
        SpringTransactionTracker.register(transactionManager);

        final List<TransactionExecutionListener> listeners = new ArrayList<>(transactionManager.getTransactionExecutionListeners());
        assertEquals(2, listeners.size());
        assertTrue(listeners.get(0) instanceof SpringTransactionTracker);
        assertSame(other, listeners.get(1));

        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register((ConfigurableTransactionManager[]) null));
        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register(new DataSourceTransactionManager(dataSourceB), null));
    }

    @Test
    void registrar_replacesDuplicateTrackersOnceAndPreservesOtherListenersInOrder() {
        final SpringTransactionTracker.Registrar registrar = new SpringTransactionTracker.Registrar();
        final DataSource dataSource = mock(DataSource.class);
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        final TransactionExecutionListener first = new TransactionExecutionListener() {
        };
        final TransactionExecutionListener second = new TransactionExecutionListener() {
        };
        manager.setTransactionExecutionListeners(List.of(first, new SpringTransactionTracker(), second, new SpringTransactionTracker()));

        assertSame(dataSource, registrar.postProcessAfterInitialization(dataSource, "source"));
        assertSame(manager, registrar.postProcessAfterInitialization(manager, "manager"));
        final List<TransactionExecutionListener> registered = List.copyOf(manager.getTransactionExecutionListeners());
        assertInstanceOf(SpringTransactionTracker.class, registered.getFirst());
        assertEquals(List.of(registered.getFirst(), first, second), registered);

        assertSame(manager, registrar.postProcessAfterInitialization(manager, "manager"));
        assertEquals(registered, List.copyOf(manager.getTransactionExecutionListeners()));
        verifyNoInteractions(dataSource);
    }

    @Test
    void registrar_registersATrackerFirstWithEveryTransactionManagerOfTheContext() {
        final DataSource dataSourceA = mock(DataSource.class);
        final DataSource dataSourceB = mock(DataSource.class);
        final TransactionExecutionListener other = new TransactionExecutionListener() {
        };

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(SpringTransactionTracker.Registrar.class);
            context.registerBean("first", DataSourceTransactionManager.class, () -> {
                final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSourceA);
                transactionManager.addListener(other);
                return transactionManager;
            });
            context.registerBean("second", DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSourceB));
            context.refresh();

            for (final DataSourceTransactionManager transactionManager : context.getBeansOfType(DataSourceTransactionManager.class).values()) {
                final List<TransactionExecutionListener> listeners = new ArrayList<>(transactionManager.getTransactionExecutionListeners());
                assertTrue(listeners.get(0) instanceof SpringTransactionTracker, listeners.toString());
                assertEquals(1, listeners.stream().filter(SpringTransactionTracker.class::isInstance).count());
            }

            assertSame(other, new ArrayList<>(context.getBean("first", DataSourceTransactionManager.class).getTransactionExecutionListeners()).get(1));
        }
    }

    // ---- Execution listener callbacks: foreign / unbound transactions ----

    @Test
    void tracker_ignoresForeignTransactionsAndJdbcTransactionsWithoutAConnectionHolder() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();
        final JdbcTransactionObjectSupport unbound = new JdbcTransactionObjectSupport() {
            @Override
            public boolean isRollbackOnly() {
                return false;
            }
        };

        final var empty = new DefaultTransactionStatus("empty", null, false, false, true, false, false, null);
        tracker.beforeBegin(empty);
        tracker.afterBegin(empty, null);
        assertNull(SpringTransactionOwners.ofTransaction(empty));
        tracker.afterCommit(empty, null);

        for (final Object transaction : List.of(new Object(), unbound)) {
            for (final boolean newTransaction : List.of(true, false)) {
                final DefaultTransactionStatus status = new DefaultTransactionStatus("nested", transaction, newTransaction, false, true, false, false, null);
                tracker.beforeBegin(status);
                tracker.afterBegin(status, null);
                assertNull(SpringTransactionOwners.ofTransaction(status));
                tracker.beforeRollback(status);
                tracker.afterRollback(status, null);
            }
        }
    }

    @Test
    void tracker_handlesNullExecutionStatusWithoutTransactionAndRegistersSingleton() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();

        // 1. All callbacks tolerate null TransactionExecution.
        assertDoesNotThrow(() -> tracker.beforeBegin(null));
        assertDoesNotThrow(() -> tracker.afterBegin(null, null));
        assertDoesNotThrow(() -> tracker.afterBegin(null, new RuntimeException("begin-failed")));
        assertDoesNotThrow(() -> tracker.beforeCommit(null));
        assertDoesNotThrow(() -> tracker.afterCommit(null, null));
        assertDoesNotThrow(() -> tracker.afterCommit(null, new RuntimeException("commit-failed")));
        assertDoesNotThrow(() -> tracker.beforeRollback(null));
        assertDoesNotThrow(() -> tracker.afterRollback(null, null));
        assertDoesNotThrow(() -> tracker.afterRollback(null, new RuntimeException("rollback-failed")));

        // 2. afterBegin with DefaultTransactionStatus where isNewTransaction() == true && !hasTransaction().
        final DefaultTransactionStatus statusWithoutTx = new DefaultTransactionStatus("no-tx", null, true, false, false, false, false, null) {
            @Override
            public boolean isNewTransaction() {
                return true;
            }
        };
        assertTrue(statusWithoutTx.isNewTransaction());
        assertFalse(statusWithoutTx.hasTransaction());
        assertThrows(IllegalStateException.class, statusWithoutTx::getTransaction);
        assertDoesNotThrow(() -> tracker.afterBegin(statusWithoutTx, null));
        assertNull(SpringTransactionOwners.ofTransaction(statusWithoutTx));

        // 2b. afterBegin with a non-DefaultTransactionStatus TransactionExecution reporting isNewTransaction() == true.
        final TransactionExecution customExecution = new TransactionExecution() {
            @Override
            public String getTransactionName() {
                return "custom-tx";
            }

            @Override
            public boolean isNewTransaction() {
                return true;
            }

            @Override
            public void setRollbackOnly() {
            }

            @Override
            public boolean isRollbackOnly() {
                return false;
            }

            @Override
            public boolean isCompleted() {
                return false;
            }
        };
        assertDoesNotThrow(() -> tracker.afterBegin(customExecution, null));
        assertNull(SpringTransactionOwners.ofTransaction(customExecution));

        // 3. register(tm1, tm2) installs the same singleton INSTANCE first on both managers and replaces prior trackers.
        final DataSource ds = mock(DataSource.class);
        final DataSourceTransactionManager tm1 = new DataSourceTransactionManager(ds);
        final DataSourceTransactionManager tm2 = new DataSourceTransactionManager(ds);
        final TransactionExecutionListener customListener = new TransactionExecutionListener() {
        };
        tm1.setTransactionExecutionListeners(List.of(customListener));
        tm2.setTransactionExecutionListeners(List.of(new SpringTransactionTracker(), customListener));

        SpringTransactionTracker.register(tm1, tm2);

        final List<TransactionExecutionListener> listeners1 = new ArrayList<>(tm1.getTransactionExecutionListeners());
        final List<TransactionExecutionListener> listeners2 = new ArrayList<>(tm2.getTransactionExecutionListeners());
        assertEquals(2, listeners1.size());
        assertEquals(2, listeners2.size());
        assertTrue(listeners1.get(0) instanceof SpringTransactionTracker);
        assertSame(listeners1.get(0), listeners2.get(0), "register(tm1, tm2) must install the same singleton INSTANCE");
        assertSame(customListener, listeners1.get(1));
        assertSame(customListener, listeners2.get(1));
    }

    @Test
    void confirmSettled_unknownIdReturnsFalseAndDeclaresIllegalStateException() throws NoSuchMethodException {
        assertFalse(SpringTransactionTracker.confirmSettled(-999_999L));
        assertTrue(List.of(SpringTransactionTracker.class.getMethod("confirmSettled", long.class).getExceptionTypes()).contains(IllegalStateException.class));
    }

    // ---- Nested scope commit and savepoint operation failures ----

    @Tag("integration")
    @Test
    void failedNestedCommitKeepsIdsOfWorkTheEnclosingTransactionCommits() throws SQLException {
        final JdbcDataSource source = newNestedRowDataSource();
        try (Connection keeper = openNestedRowDatabase(source)) {
            final NestedRowDao dao = JdbcUtil.createDao(NestedRowDao.class, source);
            final DataSourceTransactionManager manager = managerVetoingNestedCommits(source);
            // The failed nested commit then leaves the enclosing transaction committable, savepoint work included.
            manager.setGlobalRollbackOnParticipationFailure(false);
            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            final NestedRow row = new NestedRow();

            try {
                final var scope = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                dao.insert(row);
                assertEquals(77L, row.getId());
                assertThrows(IllegalStateException.class, () -> manager.commit(scope));
                // Spring reported afterRollback(scope, null), but nothing was rolled back.
                assertEquals(77L, row.getId());
            } catch (final RuntimeException | SQLException | Error e) {
                manager.rollback(outer);
                throw e;
            }

            manager.commit(outer);

            assertEquals(1, dao.count(Filters.eq("id", 77L)));
            assertEquals(77L, row.getId());
        }
    }

    @Tag("integration")
    @Test
    void failedNestedCommitRestoresIdsWhenTheEnclosingTransactionRollsBack() throws SQLException {
        final JdbcDataSource source = newNestedRowDataSource();
        try (Connection keeper = openNestedRowDatabase(source)) {
            final NestedRowDao dao = JdbcUtil.createDao(NestedRowDao.class, source);
            final DataSourceTransactionManager manager = managerVetoingNestedCommits(source);
            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            final NestedRow row = new NestedRow();

            try {
                final var scope = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                dao.insert(row);
                assertThrows(IllegalStateException.class, () -> manager.commit(scope));
            } catch (final RuntimeException | SQLException | Error e) {
                manager.rollback(outer);
                throw e;
            }

            // The failed participation marked the enclosing transaction rollback-only.
            assertThrows(UnexpectedRollbackException.class, () -> manager.commit(outer));

            assertEquals(0, dao.count(Filters.gt("id", 0)));
            assertEquals(0L, row.getId());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedSavepointReleaseWithDefaultRollbackOnCommitFailureReleasesNestedMark(final boolean synchronizedMode) throws SQLException {
        final JdbcDataSource source = newNestedRowDataSource();
        try (Connection keeper = openNestedRowDatabase(source)) {
            final AtomicBoolean failRelease = new AtomicBoolean(true);
            final DataSource proxied = proxyFailingSavepointOperation(source, failRelease, new AtomicBoolean(false));
            final NestedRowDao proxiedDao = JdbcUtil.createDao(NestedRowDao.class, proxied);
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(proxied);
            manager.setRollbackOnCommitFailure(false);
            if (!synchronizedMode) {
                manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            }
            SpringTransactionTracker.register(manager);

            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            final Object holder = TransactionSynchronizationManager.getResource(proxied);
            final SpringTransactionOwners.Owner owner = SpringTransactionOwners.of(holder);
            final NestedRow preNested = new NestedRow();
            final NestedRow nestedRow = new NestedRow();
            nestedRow.setId(0L);

            try (SqlTransaction participant = JdbcUtil.beginTransaction(proxied)) {
                proxiedDao.insert(preNested);
                assertEquals(77L, preNested.getId());

                final var nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                JdbcUtil.executeUpdate(proxied, "INSERT INTO tracker_nested_row (id) VALUES (?)", 88L);
                participant.context().addRollbackAction(() -> nestedRow.setId(-1L));

                // Default rollbackOnCommitFailure == false reports releaseSavepoint failure via afterCommit(TransactionException).
                assertThrows(TransactionSystemException.class, () -> manager.commit(nested));
                assertEquals(0L, nestedRow.getId(), "nested work was not rolled back; its rollback action must stay deferred");
                if (!synchronizedMode) {
                    assertEquals(false, owner.activeUnsynchronizedNestedEntries().contains(nested),
                            "ended nested scope must be removed from activeUnsynchronizedNestedEntries");
                }

                // Rolling back the enclosing participant must not be blocked by the stale nested mark.
                participant.rollbackIfNotCommitted();
                assertEquals(0L, preNested.getId(), "pre-nested ID must be restored immediately after participant rollback");
                assertEquals(-1L, nestedRow.getId());
            } finally {
                manager.rollback(outer);
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedSavepointRollbackReleasesNestedMark(final boolean synchronizedMode) throws SQLException {
        final JdbcDataSource source = newNestedRowDataSource();
        try (Connection keeper = openNestedRowDatabase(source)) {
            final AtomicBoolean failRollback = new AtomicBoolean(true);
            final DataSource proxied = proxyFailingSavepointOperation(source, new AtomicBoolean(false), failRollback);
            final NestedRowDao proxiedDao = JdbcUtil.createDao(NestedRowDao.class, proxied);
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(proxied);
            if (!synchronizedMode) {
                manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            }
            SpringTransactionTracker.register(manager);

            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            final Object holder = TransactionSynchronizationManager.getResource(proxied);
            final SpringTransactionOwners.Owner owner = SpringTransactionOwners.of(holder);
            final NestedRow preNested = new NestedRow();
            final NestedRow nestedRow = new NestedRow();
            nestedRow.setId(0L);

            try (SqlTransaction participant = JdbcUtil.beginTransaction(proxied)) {
                proxiedDao.insert(preNested);
                assertEquals(77L, preNested.getId());

                final var nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                JdbcUtil.executeUpdate(proxied, "INSERT INTO tracker_nested_row (id) VALUES (?)", 88L);
                participant.context().addRollbackAction(() -> nestedRow.setId(-1L));

                // rollback(Savepoint) failure arrives at afterRollback with non-null rollbackFailure.
                assertThrows(TransactionSystemException.class, () -> manager.rollback(nested));
                assertEquals(0L, nestedRow.getId(), "nested work rollback failed; its rollback action must stay deferred");
                if (!synchronizedMode) {
                    assertEquals(false, owner.activeUnsynchronizedNestedEntries().contains(nested),
                            "ended nested scope must be removed from activeUnsynchronizedNestedEntries");
                }

                // Rolling back the enclosing participant must not be blocked by the stale nested mark.
                participant.rollbackIfNotCommitted();
                assertEquals(0L, preNested.getId(), "pre-nested ID must be restored immediately after participant rollback");
                assertEquals(-1L, nestedRow.getId());
            } finally {
                manager.rollback(outer);
            }
        }
    }

    // ---- Savepoint callback failures ----

    @Tag("integration")
    @Test
    void failedSavepointCallbackDoesNotHoldBackALaterParticipantRollback() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        SpringTransactionTracker.register(manager);

        final List<String> undone = new ArrayList<>();
        final IllegalStateException callbackFailure = new IllegalStateException("savepointRollback failed");
        final TransactionStatus outer = manager.getTransaction(new DefaultTransactionDefinition());

        try (SqlTransaction participant = JdbcUtil.beginTransaction(source)) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void savepointRollback(final Object savepoint) {
                    throw callbackFailure;
                }
            });
            participant.context().addRollbackAction(() -> undone.add("before the scope"));

            // Held strongly until the end: a collected status would release its mark on its own.
            final TransactionStatus nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
            participant.context().addRollbackAction(() -> undone.add("in the scope"));

            assertSame(callbackFailure, assertThrows(IllegalStateException.class, () -> manager.rollback(nested)));
            assertEquals(List.of(), undone, "nothing was rolled back yet");

            participant.rollbackIfNotCommitted();
            assertEquals(List.of("in the scope", "before the scope"), undone);
            assertEquals(true, nested.isCompleted());
        } finally {
            manager.rollback(outer);
        }

        assertEquals(List.of("in the scope", "before the scope"), undone);
    }

    @Tag("integration")
    @Test
    void failedSavepointCallbackDoesNotLoseTheActionsOfAnUnsynchronizedOwner() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final JdbcDataSource otherSource = new JdbcDataSource();
        otherSource.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        final DataSourceTransactionManager otherManager = new DataSourceTransactionManager(otherSource);
        SpringTransactionTracker.register(manager, otherManager);

        final List<String> undone = new ArrayList<>();
        final IllegalStateException callbackFailure = new IllegalStateException("savepointRollback failed");
        final TransactionStatus outer = manager.getTransaction(new DefaultTransactionDefinition());

        try (SqlTransaction participant = JdbcUtil.beginTransaction(source)) {
            participant.context().addRollbackAction(() -> undone.add("before the scope"));

            // Spring calls the synchronizations of the innermost transaction, also for a savepoint of another manager.
            final TransactionStatus other = otherManager.getTransaction(new DefaultTransactionDefinition());
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void savepointRollback(final Object savepoint) {
                        throw callbackFailure;
                    }
                });
                final TransactionStatus nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                participant.context().addRollbackAction(() -> undone.add("in the scope"));

                assertSame(callbackFailure, assertThrows(IllegalStateException.class, () -> manager.rollback(nested)));
                assertEquals(List.of(), undone, "nothing was rolled back yet");

                // Without synchronization nothing runs the actions held back here when the owner completes.
                participant.rollbackIfNotCommitted();
                assertEquals(List.of("in the scope", "before the scope"), undone);
                assertEquals(true, nested.isCompleted());
            } finally {
                otherManager.rollback(other);
            }
        } finally {
            manager.rollback(outer);
        }
    }

    private static JdbcDataSource newNestedRowDataSource() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        return source;
    }

    private static Connection openNestedRowDatabase(final JdbcDataSource source) throws SQLException {
        final Connection connection = source.getConnection();
        JdbcUtil.executeUpdate(connection, "CREATE TABLE tracker_nested_row (id BIGINT PRIMARY KEY)");
        return connection;
    }

    private static DataSourceTransactionManager managerVetoingNestedCommits(final JdbcDataSource source) {
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        SpringTransactionTracker.register(manager);
        manager.addListener(new TransactionExecutionListener() {
            @Override
            public void beforeCommit(final TransactionExecution transaction) {
                if (transaction.isNested()) {
                    throw new IllegalStateException("veto");
                }
            }
        });
        return manager;
    }

    private static DataSource proxyFailingSavepointOperation(final DataSource delegate, final AtomicBoolean failRelease, final AtomicBoolean failRollback) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
            try {
                final Object result = method.invoke(delegate, args);
                if (method.getName().equals("getConnection") && result instanceof final Connection conn) {
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (cProxy, cMethod, cArgs) -> {
                        if (failRelease.get() && cMethod.getName().equals("releaseSavepoint")) {
                            throw new SQLException("releaseSavepoint failed");
                        }
                        if (failRollback.get() && cMethod.getName().equals("rollback") && cArgs != null && cArgs.length == 1 && cArgs[0] instanceof Savepoint) {
                            throw new SQLException("rollback(Savepoint) failed");
                        }
                        try {
                            return cMethod.invoke(conn, cArgs);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
                }
                return result;
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }
}
