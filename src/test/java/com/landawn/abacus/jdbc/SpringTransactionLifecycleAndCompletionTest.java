package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;

import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.core.InfrastructureProxy;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.AbstractTransactionStatus;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcUtil.SpringRollbackActions;
import com.landawn.abacus.jdbc.SpringTransactionOwners.Owner;
import com.landawn.abacus.util.Throwables;

/**
 * Spring transaction lifecycle, completion safety, scope tracking, rollback action synchronization,
 * and suspension across proxies and leaked outside-transaction rollbacks.
 */
class SpringTransactionLifecycleAndCompletionTest extends TestBase {

    @AfterEach
    void ensureSpringSynchronizationCleared() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    // ---- Completion callback safety and cache observations ----

    @ParameterizedTest(name = "afterCommit={0}, tracked={1}, proxy={2}, rollback={3}")
    @CsvSource({ "true,true,false,false", "false,true,false,false", "true,false,false,false", "false,false,false,false", "true,true,true,false",
            "false,true,true,false", "false,true,false,true", "false,false,false,true", "false,true,true,true" })
    void independentCallbackTransactionsCommitAndRefreshCaches(final boolean afterCommit, final boolean tracked, final boolean proxy, final boolean rollback)
            throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection();
             ExecutorService reader = Executors.newSingleThreadExecutor()) {
            initializeCacheTable(keeper);
            final var dao = cachedDao(proxy ? new TransactionAwareDataSourceProxy(ds) : ds);
            final var manager = new DataSourceTransactionManager(ds);
            if (tracked) {
                SpringTransactionTracker.register(manager);
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                insertCached(dao, 2);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    private void work() {
                        capture(failure, () -> {
                            dao.addItemOnItsOwn(3);
                            final TransactionTemplate independent = new TransactionTemplate(manager);
                            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                            independent.executeWithoutResult(inner -> insertCached(dao, 4));
                            assertEquals(rollback ? 3 : 4, reader.submit(dao::cachedCount).get(10, TimeUnit.SECONDS));
                        });
                    }

                    @Override
                    public void afterCommit() {
                        if (afterCommit) {
                            work();
                        }
                    }

                    @Override
                    public void afterCompletion(final int outcome) {
                        if (!afterCommit) {
                            work();
                        }
                    }
                });
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(rollback ? 3 : 4, countCacheTable(keeper));
            assertEquals(rollback ? 3 : 4, reader.submit(dao::cachedCount).get(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest(name = "afterCommit={0}, failedReset={1}")
    @CsvSource({ "true,false", "false,false", "true,true", "false,true" })
    void callbackWorkOnAPreboundConnectionCanOutliveCompletionAndLeaveStaleCache(final boolean afterCommit, final boolean failedReset) throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection();
             Connection physical = ds.getConnection();
             ExecutorService reader = Executors.newSingleThreadExecutor()) {
            initializeCacheTable(keeper);
            Connection bound = physical;
            if (failedReset) {
                bound = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                    if (method.getName().equals("setAutoCommit") && Boolean.TRUE.equals(args[0])) {
                        throw new SQLException("reset failed");
                    }
                    try {
                        return method.invoke(physical, args);
                    } catch (final InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
            } else {
                physical.setAutoCommit(false);
            }
            TransactionSynchronizationManager.bindResource(ds, new ConnectionHolder(bound));
            try {
                final var dao = cachedDao(ds);
                final var manager = new DataSourceTransactionManager(ds);
                SpringTransactionTracker.register(manager);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                new TransactionTemplate(manager).executeWithoutResult(status -> {
                    insertCached(dao, 2);
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private void work() {
                            capture(failure, () -> dao.addItem(3));
                        }

                        @Override
                        public void afterCommit() {
                            if (afterCommit) {
                                work();
                            }
                        }

                        @Override
                        public void afterCompletion(final int outcome) {
                            if (!afterCommit) {
                                work();
                            }
                        }
                    });
                });
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                assertEquals(2, reader.submit(dao::cachedCount).get(10, TimeUnit.SECONDS));
                physical.commit();
                assertEquals(3, countCacheTable(keeper), "the unsupported callback write remained pending after Spring completed");
                assertEquals(2, reader.submit(dao::cachedCount).get(10, TimeUnit.SECONDS),
                        "the original completion report cannot invalidate a refill made before the callback write's later commit");
            } finally {
                TransactionSynchronizationManager.unbindResourceIfPossible(ds);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void executionListenerSqlReachesJdbcWithoutSynchronization(final boolean rollback) throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeCacheTable(keeper);
            final var dao = cachedDao(ds);
            final var manager = new DataSourceTransactionManager(ds);
            manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            SpringTransactionTracker.register(manager);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            manager.addListener(new TransactionExecutionListener() {
                private void work() {
                    capture(failure, () -> {
                        dao.addItem(3);
                        dao.addItemOnItsOwn(4);
                    });
                }

                @Override
                public void afterCommit(final TransactionExecution transaction, final Throwable commitFailure) {
                    work();
                }

                @Override
                public void afterRollback(final TransactionExecution transaction, final Throwable rollbackFailure) {
                    work();
                }
            });
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                insertCached(dao, 2);
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(rollback ? 3 : 4, countCacheTable(keeper));
            assertEquals(rollback ? 3 : 4, dao.cachedCount());
        }
    }

    @ParameterizedTest(name = "tracked={0}, afterCommit={1}, innerRollback={2}")
    @CsvSource({ "false,true,false", "true,true,false", "false,false,false", "true,false,false", "false,false,true", "true,false,true" })
    void anotherManagersCallbacksDoNotRejectSqlOnAnActiveOwner(final boolean tracked, final boolean afterCommit, final boolean innerRollback) throws Exception {
        final JdbcDataSource a = completionDataSource();
        final JdbcDataSource b = completionDataSource();
        try (Connection keeper = a.getConnection()) {
            initializeCacheTable(keeper);
            final var outerManager = new DataSourceTransactionManager(a);
            final var innerManager = new DataSourceTransactionManager(b);
            if (tracked) {
                SpringTransactionTracker.register(outerManager, innerManager);
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger callbackCalls = new AtomicInteger();
            new TransactionTemplate(outerManager).executeWithoutResult(outer -> {
                new TransactionTemplate(innerManager).executeWithoutResult(inner -> {
                    JdbcUtil.getConnection(b);
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private void work() {
                            capture(failure, () -> {
                                assertEquals(1, JdbcUtil.executeUpdate(a, "INSERT INTO cache_tx_item VALUES (2, 'outer')"));
                                callbackCalls.incrementAndGet();
                            });
                        }

                        @Override
                        public void afterCommit() {
                            if (afterCommit) {
                                work();
                            }
                        }

                        @Override
                        public void afterCompletion(final int status) {
                            if (!afterCommit) {
                                work();
                            }
                        }
                    });
                    if (innerRollback) {
                        inner.setRollbackOnly();
                    }
                });
                capture(failure, () -> JdbcUtil.executeUpdate(a, "INSERT INTO cache_tx_item VALUES (3, 'after B')"));
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                assertEquals(1, callbackCalls.get(), "B's selected completion callback must successfully write to active A exactly once");
                outer.setRollbackOnly();
            });
            assertEquals(1, countCacheTable(keeper), "the callback's write still belongs to A and rolls back with it");
        }
    }

    @ParameterizedTest(name = "beforeCompletion={0}, tracked={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void synchronizationWorkBeforeTheCommitRemainsAllowed(final boolean beforeCompletion, final boolean tracked) throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeCacheTable(keeper);
            final var dao = cachedDao(ds);
            final var manager = new DataSourceTransactionManager(ds);
            if (tracked) {
                SpringTransactionTracker.register(manager);
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    private void work() {
                        capture(failure, () -> {
                            dao.addItem(2);
                            assertEquals(1, JdbcUtil.executeQuery(ds, "SELECT * FROM FINAL TABLE (INSERT INTO cache_tx_item VALUES (3, 'early'))").size());
                        });
                    }

                    @Override
                    public void beforeCommit(final boolean readOnly) {
                        if (!beforeCompletion) {
                            work();
                        }
                    }

                    @Override
                    public void beforeCompletion() {
                        if (beforeCompletion) {
                            work();
                        }
                    }
                });
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(3, countCacheTable(keeper));
            assertEquals(3, dao.cachedCount());
        }
    }

    @ParameterizedTest(name = "rollback={0}, synchronization={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void executionListenerSqlBeforeThePhysicalOutcomeJoinsTheOriginalTransaction(final boolean rollback, final boolean synchronization) throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeCacheTable(keeper);
            final var dao = cachedDao(ds);
            final AtomicBoolean physicalOutcomeStarted = new AtomicBoolean();
            final AtomicBoolean checked = new AtomicBoolean();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final var manager = new DataSourceTransactionManager(ds) {
                @Override
                protected void doCommit(final DefaultTransactionStatus status) {
                    physicalOutcomeStarted.set(true);
                    super.doCommit(status);
                }

                @Override
                protected void doRollback(final DefaultTransactionStatus status) {
                    physicalOutcomeStarted.set(true);
                    super.doRollback(status);
                }
            };
            if (!synchronization) {
                manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            }
            SpringTransactionTracker.register(manager);
            manager.addListener(new TransactionExecutionListener() {
                @Override
                public void afterBegin(final TransactionExecution transaction, final Throwable beginFailure) {
                    capture(failure, () -> dao.addItem(2));
                }

                private void check() {
                    capture(failure, () -> {
                        assertFalse(physicalOutcomeStarted.get());
                        assertEquals(1, countCacheTable(keeper), "the transaction's writes have not committed");
                        dao.addItem(4);
                        assertEquals(1, JdbcUtil.executeQuery(ds, "SELECT 1").size());
                        checked.set(true);
                    });
                }

                @Override
                public void beforeCommit(final TransactionExecution transaction) {
                    check();
                }

                @Override
                public void beforeRollback(final TransactionExecution transaction) {
                    check();
                }
            });
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                insertCached(dao, 3);
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(checked.get());
            assertTrue(physicalOutcomeStarted.get());
            assertEquals(rollback ? 1 : 4, countCacheTable(keeper));
            assertEquals(rollback ? 1 : 4, dao.cachedCount());
        }
    }

    @ParameterizedTest(name = "tracked={0}, lateScope={1}, rollback={2}, rollbackScope={3}")
    @CsvSource({ "true,false,false,false", "true,false,true,false", "true,true,false,false", "true,true,true,false", "true,false,false,true",
            "true,true,false,true" })
    void aLaterCompletionCallbackCannotCompleteAScopeOnTheCompletedTransaction(final boolean tracked, final boolean lateScope, final boolean rollback,
            final boolean rollbackScope) throws Exception {
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeCacheTable(keeper);
            final var manager = new DataSourceTransactionManager(ds);
            if (tracked) {
                SpringTransactionTracker.register(manager);
            }
            final SqlTransaction[] scope = new SqlTransaction[1];
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean checked = new AtomicBoolean();
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                if (!lateScope) {
                    scope[0] = JdbcUtil.beginTransaction(ds);
                }
                capture(failure, () -> {
                    try (Statement statement = DataSourceUtils.getConnection(ds).createStatement()) {
                        statement.executeUpdate("INSERT INTO cache_tx_item VALUES (2, 'original')");
                    }
                });
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCompletion() {
                        capture(failure, () -> {
                            if (lateScope) {
                                scope[0] = JdbcUtil.beginTransaction(ds);
                            }
                            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                                @Override
                                public void afterCompletion(final int outcome) {
                                    capture(failure, () -> {
                                        assertEquals(rollback ? 1 : 2, countCacheTable(keeper));
                                        if (rollbackScope) {
                                            assertThrows(IllegalStateException.class, scope[0]::rollbackIfNotCommitted);
                                            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, scope[0].status());
                                        } else {
                                            assertThrows(IllegalStateException.class, scope[0]::commit);
                                            assertEquals(SqlTransaction.Status.FAILED_COMMIT, scope[0].status());
                                        }
                                        checked.set(true);
                                    });
                                }
                            });
                        });
                    }
                });
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(checked.get());
            assertEquals(rollback ? 1 : 2, countCacheTable(keeper));
        }
    }

    @ParameterizedTest(name = "operation={0}, phase={1}")
    @MethodSource("completionExecutions")
    void previouslyPreparedStatementsReachJdbcDuringCompletion(final String operation, final String phase) throws Exception {
        final boolean rollback = phase.equals("afterCompletionRollback");
        final JdbcDataSource ds = completionDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeCacheTable(keeper);
            final var manager = new DataSourceTransactionManager(ds);
            SpringTransactionTracker.register(manager);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean executed = new AtomicBoolean();
            final PreparedStatement[] statement = new PreparedStatement[1];
            try {
                new TransactionTemplate(manager).executeWithoutResult(status -> {
                    try {
                        JdbcUtil.executeUpdate(ds, "INSERT INTO cache_tx_item VALUES (2, 'original')");
                        final String insert = "INSERT INTO cache_tx_item VALUES (3, 'late')";
                        statement[0] = JdbcUtil.getConnection(ds)
                                .prepareStatement(operation.equals("query") ? "SELECT * FROM FINAL TABLE (" + insert + ")" : insert);
                        if (operation.equals("batch") || operation.equals("largeBatch")) {
                            statement[0].addBatch();
                        }
                    } catch (final SQLException ex) {
                        throw new IllegalStateException(ex);
                    }
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private void work() {
                            capture(failure, () -> {
                                assertEquals(rollback ? 1 : 2, countCacheTable(keeper));
                                switch (operation) {
                                    case "update" -> assertEquals(1, JdbcUtil.executeUpdate(statement[0]));
                                    case "largeUpdate" -> assertEquals(1L, JdbcUtil.executeLargeUpdate(statement[0]));
                                    case "batch" -> assertEquals(1, JdbcUtil.executeBatch(statement[0])[0]);
                                    case "largeBatch" -> assertEquals(1L, JdbcUtil.executeLargeBatch(statement[0])[0]);
                                    case "execute" -> {
                                        assertFalse(JdbcUtil.execute(statement[0]));
                                        assertEquals(1, statement[0].getUpdateCount());
                                    }
                                    case "query" -> {
                                        try (ResultSet result = JdbcUtil.executeQuery(statement[0])) {
                                            assertTrue(result.next());
                                            assertEquals(3, result.getInt(1));
                                            assertFalse(result.next());
                                        }
                                    }
                                    default -> throw new AssertionError(operation);
                                }
                                executed.set(true);
                            });
                        }

                        @Override
                        public void afterCommit() {
                            if (phase.equals("afterCommit")) {
                                work();
                            }
                        }

                        @Override
                        public void afterCompletion(final int outcome) {
                            if (!phase.equals("afterCommit")) {
                                work();
                            }
                        }
                    });
                    if (rollback) {
                        status.setRollbackOnly();
                    }
                });
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                assertTrue(executed.get(), "the completion callback must have executed SQL");
                assertEquals(rollback ? 2 : 3, countCacheTable(keeper));
            } finally {
                if (statement[0] != null) {
                    statement[0].close();
                }
            }
        }
    }

    private static Stream<Arguments> completionExecutions() {
        return Stream.of("update", "largeUpdate", "batch", "largeBatch", "execute", "query")
                .flatMap(
                        operation -> Stream.of("afterCommit", "afterCompletionCommit", "afterCompletionRollback").map(phase -> Arguments.of(operation, phase)));
    }

    @ParameterizedTest(name = "registerInAfterCommit={0}, innerRollback={1}")
    @CsvSource({ "false,false", "false,true", "true,false" })
    void aLateScopeOnAnActiveOuterTransactionRemainsUsableAfterTheInnerCompletion(final boolean registerInAfterCommit, final boolean innerRollback)
            throws Exception {
        final JdbcDataSource a = completionDataSource();
        final JdbcDataSource b = completionDataSource();
        final PreparedQuery[] query = new PreparedQuery[1];
        final SqlTransaction[] scope = new SqlTransaction[1];
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final var outerManager = new DataSourceTransactionManager(a);
        final var innerManager = new DataSourceTransactionManager(b);
        SpringTransactionTracker.register(outerManager, innerManager);
        try {
            new TransactionTemplate(outerManager).executeWithoutResult(outer -> {
                new TransactionTemplate(innerManager).executeWithoutResult(inner -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private void prepare() {
                            capture(failure, () -> {
                                scope[0] = JdbcUtil.beginTransaction(a);
                                query[0] = JdbcUtil.prepareQuery(a, "SELECT 1").closeAfterExecution(false);
                            });
                        }

                        @Override
                        public void beforeCompletion() {
                            if (!registerInAfterCommit) {
                                prepare();
                            }
                        }

                        @Override
                        public void afterCommit() {
                            if (registerInAfterCommit) {
                                prepare();
                            }
                        }

                        @Override
                        public void afterCompletion(final int status) {
                            capture(failure, () -> assertEquals(1, query[0].queryForInt().orElseThrow()));
                        }
                    });
                    if (innerRollback) {
                        inner.setRollbackOnly();
                    }
                });
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                try {
                    assertEquals(1, query[0].queryForInt().orElseThrow(), "A's own record remains active after B's callbacks");
                    scope[0].commit();
                } catch (final SQLException ex) {
                    throw new IllegalStateException(ex);
                } finally {
                    scope[0].close();
                }
            });
        } finally {
            if (query[0] != null) {
                query[0].close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aLateSynchronizationKeepsItsCompletionObservation(final boolean rollback) {
        final JdbcDataSource ds = completionDataSource();
        final AtomicReference<SpringRollbackActions> synchronization = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final PreparedQuery[] query = new PreparedQuery[1];
        try {
            new TransactionTemplate(SpringTestTransactions.manager(ds)).executeWithoutResult(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCompletion() {
                        capture(failure, () -> {
                            try (SqlTransaction scope = JdbcUtil.beginTransaction(ds)) {
                                query[0] = JdbcUtil.prepareQuery(ds, "SELECT 1").closeAfterExecution(false);
                                synchronization.set(SpringRollbackActions.registerFirst(null));
                                scope.commit();
                            }
                        });
                    }

                    @Override
                    public void afterCompletion(final int outcome) {
                        capture(failure, () -> {
                            assertTrue(synchronization.get().completing);
                            assertThrows(IllegalStateException.class, () -> query[0].queryForInt());
                        });
                    }
                });
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(synchronization.get().completing);
            assertThrows(IllegalStateException.class, () -> query[0].queryForInt());
        } finally {
            if (query[0] != null) {
                query[0].close();
            }
        }
    }

    @ParameterizedTest(name = "rollback={0}, error={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aThrowingBeforeCompletionDoesNotHideCompletion(final boolean rollback, final boolean error) {
        final AtomicReference<SpringRollbackActions> synchronization = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        new TransactionTemplate(new DataSourceTransactionManager(completionDataSource())).executeWithoutResult(status -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public int getOrder() {
                    return Ordered.HIGHEST_PRECEDENCE;
                }

                @Override
                public void beforeCompletion() {
                    if (error) {
                        throw new AssertionError("beforeCompletion failed");
                    }
                    throw new IllegalStateException("beforeCompletion failed");
                }
            });
            synchronization.set(SpringRollbackActions.registerFirst(null));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(final int outcome) {
                    capture(failure, () -> assertTrue(synchronization.get().completing));
                }
            });
            if (rollback) {
                status.setRollbackOnly();
            }
        });
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertTrue(synchronization.get().completing);
    }

    @Test
    void aMissingReportWarningRunsOutsideThePendingMapMonitor() throws Exception {
        final Class<?> pending = Class.forName(DaoImpl.class.getName() + "$PendingCommits");
        final Class<?> generations = Class.forName(DaoImpl.class.getName() + "$CacheGenerations");
        final Method add = pending.getDeclaredMethod("add", String.class, Object.class);
        final Method isPending = pending.getDeclaredMethod("isPending", int.class);
        final Method slotOf = generations.getDeclaredMethod("slotOf", String.class);
        final Field holders = pending.getDeclaredField("holders");
        add.setAccessible(true);
        isPending.setAccessible(true);
        slotOf.setAccessible(true);
        holders.setAccessible(true);
        final AtomicBoolean ended = new AtomicBoolean();
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), ended::get, "warning-lock-test");
        final String table = "warning_lock_test";
        add.invoke(null, table, owner);
        final int slot = (int) slotOf.invoke(null, table);
        final Object map = ((AtomicReferenceArray<?>) holders.get(null)).get(slot);
        final AtomicBoolean logged = new AtomicBoolean();
        final AtomicBoolean locked = new AtomicBoolean();
        final AbstractAppender appender = new AbstractAppender("warning-lock-test", null, PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                logged.set(true);
                locked.set(Thread.holdsLock(map));
            }
        };
        final String loggerName = SpringTransactionOwners.class.getName();
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        final var config = context.getConfiguration();
        final LoggerConfig previous = config.getLoggers().get(loggerName);
        final LoggerConfig logger = new LoggerConfig(loggerName, Level.WARN, false);
        appender.start();
        logger.addAppender(appender, Level.WARN, null);
        try {
            if (previous != null) {
                config.removeLogger(loggerName);
            }
            config.addLogger(loggerName, logger);
            context.updateLoggers();
            ended.set(true);
            assertTrue((boolean) isPending.invoke(null, slot));
            assertTrue(logged.get());
            assertFalse(locked.get(), "external logging must not hold the pending-writes map monitor");
        } finally {
            config.removeLogger(loggerName);
            if (previous != null) {
                config.addLogger(loggerName, previous);
            }
            context.updateLoggers();
            appender.stop();
            owner.completed();
            isPending.invoke(null, slot);
        }
    }

    // ---- Scope lifecycle and tracking requirements ----

    @ParameterizedTest(name = "rollback={0}, operation={1}")
    @CsvSource({ "false,commit", "true,commit", "false,rollback", "true,rollback", "false,query", "true,query" })
    void anEarlierCompletionCannotUseAParticipatingScope(final boolean rollback, final String operation) throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeItemTable(keeper);
            final SqlTransaction[] scope = new SqlTransaction[1];
            final PreparedQuery[] query = new PreparedQuery[1];
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger checks = new AtomicInteger();
            try {
                new TransactionTemplate(trackedManager(ds, true)).executeWithoutResult(status -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public int getOrder() {
                            return Ordered.HIGHEST_PRECEDENCE;
                        }

                        private void check() {
                            capture(failure, () -> {
                                assertEquals(rollback ? 0 : 1, countItemTable(keeper));
                                if (operation.equals("rollback")) {
                                    assertThrows(IllegalStateException.class, scope[0]::rollbackIfNotCommitted);
                                    assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, scope[0].status());
                                } else {
                                    if (operation.equals("query")) {
                                        assertThrows(IllegalStateException.class, () -> query[0].queryForInt());
                                    }
                                    assertThrows(IllegalStateException.class, scope[0]::commit);
                                    assertEquals(SqlTransaction.Status.FAILED_COMMIT, scope[0].status());
                                }
                                checks.incrementAndGet();
                            });
                        }

                        @Override
                        public void afterCommit() {
                            if (!rollback) {
                                check();
                            }
                        }

                        @Override
                        public void afterCompletion(final int outcome) {
                            if (rollback) {
                                check();
                            }
                        }
                    });
                    scope[0] = JdbcUtil.beginTransaction(ds);
                    capture(failure, () -> query[0] = JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM item").closeAfterExecution(false));
                    writeItem(ds, 1);
                    if (rollback) {
                        status.setRollbackOnly();
                    }
                });
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                assertEquals(1, checks.get(), "the earlier completion callback must exercise the scope exactly once");
                assertEquals(rollback ? 0 : 1, countItemTable(keeper));
            } finally {
                if (query[0] != null) {
                    query[0].close();
                }
                if (scope[0] != null) {
                    scope[0].close();
                }
            }
        }
    }

    @Test
    void anEarlierAfterCompletionRejectsALateScopeWithoutItsBeforeCompletionNotification() throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeItemTable(keeper);
            final SqlTransaction[] scope = new SqlTransaction[1];
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger checks = new AtomicInteger();
            try {
                new TransactionTemplate(trackedManager(ds, true)).executeWithoutResult(status -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public int getOrder() {
                            return Ordered.HIGHEST_PRECEDENCE;
                        }

                        @Override
                        public void beforeCompletion() {
                            capture(failure, () -> scope[0] = JdbcUtil.beginTransaction(ds));
                        }

                        @Override
                        public void afterCompletion(final int outcome) {
                            capture(failure, () -> {
                                assertEquals(STATUS_ROLLED_BACK, outcome);
                                assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
                                assertEquals(0, countItemTable(keeper));
                                assertThrows(IllegalStateException.class, scope[0]::commit);
                                assertEquals(SqlTransaction.Status.FAILED_COMMIT, scope[0].status());
                                checks.incrementAndGet();
                            });
                        }
                    });
                    capture(failure, () -> {
                        final Connection connection = DataSourceUtils.getConnection(ds);
                        try (Statement statement = connection.createStatement()) {
                            statement.executeUpdate("INSERT INTO item VALUES (1)");
                        } finally {
                            DataSourceUtils.releaseConnection(connection, ds);
                        }
                    });
                    status.setRollbackOnly();
                });
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                assertEquals(1, checks.get(), "the earlier afterCompletion callback must exercise the late scope");
                assertEquals(0, countItemTable(keeper));
            } finally {
                if (scope[0] != null) {
                    scope[0].close();
                }
            }
        }
    }

    @Test
    void beforeCompletionWorkStillJoinsItsActiveTrackedOwner() throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeItemTable(keeper);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger checks = new AtomicInteger();
            new TransactionTemplate(trackedManager(ds, true)).executeWithoutResult(status -> {
                writeItem(ds, 1);
                final Connection original = JdbcUtil.getConnection(ds);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCompletion() {
                        capture(failure, () -> {
                            try (SqlTransaction scope = JdbcUtil.beginTransaction(ds)) {
                                assertSame(original, scope.connection());
                                scope.commit();
                                assertEquals(SqlTransaction.Status.COMMITTED, scope.status());
                            }
                            assertEquals(0, countItemTable(keeper), "the participating scope must leave the physical commit to Spring");
                            checks.incrementAndGet();
                        });
                    }
                });
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(1, checks.get(), "beforeCompletion must open and complete the participating scope");
            assertEquals(1, countItemTable(keeper));
        }
    }

    @ParameterizedTest(name = "rollback={0}")
    @ValueSource(booleans = { false, true })
    void trackedCompletionDoesNotRunCommitInvalidationsEarly(final boolean rollback) throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeItemTable(keeper);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger invalidations = new AtomicInteger();
            final AtomicBoolean checked = new AtomicBoolean();
            new TransactionTemplate(trackedManager(ds, true)).executeWithoutResult(status -> {
                writeItem(ds, 1);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCompletion() {
                        capture(failure, () -> {
                            JdbcUtil.runAfterCommit(ds, "probe", invalidations::incrementAndGet);
                            assertEquals(0, countItemTable(keeper));
                            assertEquals(0, invalidations.get());
                            checked.set(true);
                        });
                    }
                });
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(checked.get());
            assertEquals(rollback ? 0 : 1, invalidations.get());
            assertEquals(rollback ? 0 : 1, countItemTable(keeper));
        }
    }

    @Test
    void deferredQueryChecksIgnoreAnotherThreadsSpringPhase() throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (var worker = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(trackedManager(ds, true)).executeWithoutResult(status -> {
                try (SqlTransaction scope = JdbcUtil.beginTransaction(ds)) {
                    final TransactionContext context = TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL);
                    try {
                        worker.submit(() -> {
                            TransactionSynchronizationManager.setActualTransactionActive(true);
                            try {
                                context.assertDeferredQueryCanRun();
                            } finally {
                                TransactionSynchronizationManager.clear();
                            }
                        }).get(10, TimeUnit.SECONDS);
                    } catch (final Exception e) {
                        throw new AssertionError(e);
                    }
                    scope.commit();
                }
            });
        }
    }

    @ParameterizedTest(name = "late={0}")
    @ValueSource(booleans = { false, true })
    void missingTrackingRejectsOnlyParticipationEvenWithLateFirstUse(final boolean late) throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            initializeItemTable(keeper);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean checked = new AtomicBoolean();
            new TransactionTemplate(trackedManager(ds, false)).executeWithoutResult(status -> {
                final Runnable check = () -> capture(failure, () -> {
                    final Connection spring = DataSourceUtils.getConnection(ds);
                    final IllegalStateException missing = assertThrows(IllegalStateException.class, () -> JdbcUtil.beginTransaction(ds));
                    assertTrue(missing.getMessage().contains("SpringTransactionTracker"));
                    assertFalse(spring.getAutoCommit());
                    assertFalse(spring.isClosed());
                    assertEquals(1, JdbcUtil.prepareQuery(ds, "SELECT 1").queryForInt().orElseThrow(), "scope-free queries do not require tracking");
                    writeItem(ds, 1);
                    checked.set(true);
                });
                if (late) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public int getOrder() {
                            return Ordered.HIGHEST_PRECEDENCE;
                        }

                        @Override
                        public void beforeCompletion() {
                            check.run();
                        }
                    });
                } else {
                    check.run();
                }
                status.setRollbackOnly();
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(checked.get());
            assertEquals(0, countItemTable(keeper), "ordinary SQL still belongs to the original Spring transaction");
        }
    }

    @Test
    void missingTrackingRejectsMultiElementDaoBatches() throws Exception {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        try (Connection keeper = ds.getConnection()) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE batch_record(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(40), score INT)");
            final DaoImplBatchOperationsIntegrationTest.RecordDao dao = JdbcUtil.createDao(DaoImplBatchOperationsIntegrationTest.RecordDao.class, ds);
            final List<DaoImplBatchOperationsIntegrationTest.Record> two = List.of(new DaoImplBatchOperationsIntegrationTest.Record(null, "a", 1),
                    new DaoImplBatchOperationsIntegrationTest.Record(null, "b", 2));

            new TransactionTemplate(trackedManager(ds, false)).executeWithoutResult(status -> {
                for (final Executable call : List.<Executable> of(() -> dao.batchSave(two), () -> dao.batchSave(two, List.of("name", "score")),
                        () -> dao.batchInsert(two), () -> dao.batchUpdate(two))) {
                    final IllegalStateException missing = assertThrows(IllegalStateException.class, call);
                    assertTrue(missing.getMessage().contains("SpringTransactionTracker"), missing.getMessage());
                }

                assertEquals(1, assertDoesNotThrow(() -> dao.batchInsert(List.of(new DaoImplBatchOperationsIntegrationTest.Record(null, "single", 3)))).size());
            });

            assertEquals(1, JdbcUtil.prepareQuery(keeper, "SELECT COUNT(*) FROM batch_record").queryForInt().orElseThrow());
        }
    }

    @Test
    void registeringTheTrackerAfterBeginDoesNotInventAnOwner() {
        final JdbcDataSource ds = scopeLifecycleDataSource();
        final DataSourceTransactionManager manager = trackedManager(ds, false);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            SpringTransactionTracker.register(manager);
            assertThrows(IllegalStateException.class, () -> JdbcUtil.beginTransaction(ds));
        });
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            try (SqlTransaction scope = JdbcUtil.beginTransaction(ds)) {
                scope.commit();
            }
        });
    }

    // ---- Spring suspension through InfrastructureProxy aliases ----

    private static final class SpringAlias extends DelegatingDataSource implements InfrastructureProxy {
        SpringAlias(final DataSource target) {
            super(target);
        }

        @Override
        public Object getWrappedObject() {
            return getTargetDataSource();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "target", "alias", "ignoring" })
    void workOutsideTheSpringTransactionDoesNotJoinItThroughAnotherKeyOfTheSameHolder(final String suspendedKey) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:suspended_alias_" + UUID.randomUUID());
        final DataSource alias = new SpringAlias(db);
        final DataSource suspended = "alias".equals(suspendedKey) ? alias : db;
        final DataSource other = "alias".equals(suspendedKey) ? db : alias;
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(db);
        final TransactionTemplate requiresNew = new TransactionTemplate(manager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final ConnectionHolder holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(db);
                assertSame(holder, TransactionSynchronizationManager.getResource(alias));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                insertSimpleItem(db, 1);

                final Throwables.Runnable<RuntimeException> outside = () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(suspended));
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(other));
                    insertSimpleItem(other, 2);
                    assertEquals(List.of(2), readSimpleItemIds(observer));

                    if (!"ignoring".equals(suspendedKey)) {
                        requiresNew.executeWithoutResult(inner -> {
                            assertNotSame(holder, TransactionSynchronizationManager.getResource(db));
                            assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                            insertSimpleItem(other, 3);
                            inner.setRollbackOnly();
                        });
                    }
                };

                if ("ignoring".equals(suspendedKey)) {
                    JdbcUtil.runIgnoringSpringTransaction(outside);
                } else {
                    JdbcUtil.runOutsideTransaction(suspended, outside);
                }

                assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(suspended));
                status.setRollbackOnly();
            });

            assertEquals(List.of(2), readSimpleItemIds(observer));
        }

        assertFalse(TransactionSynchronizationManager.hasResource(db));
    }

    // ---- Leaked outside-transaction rollback actions keep Spring suspended ----

    static Stream<Arguments> leakedRollbackSpringSuspensionRoutes() {
        return Stream.of("JdbcUtil.runOutsideTransaction", "SqlTransaction.runOutsideTransaction")
                .flatMap(route -> Stream.of(true, false).map(inSpringTransaction -> Arguments.of(route, inSpringTransaction)));
    }

    @ParameterizedTest(name = "{0}, inSpringTransaction={1}")
    @MethodSource("leakedRollbackSpringSuspensionRoutes")
    void rollbackActionsOfALeakedTransactionRunWhileSpringIsStillSuspended(final String route, final boolean inSpringTransaction) throws SQLException {
        final JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:outside_tx_leak_rollback_" + UUID.randomUUID());

        try (Connection keeper = dataSource.getConnection()) {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE leak_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(20))");
            }

            final List<Boolean> springUsedInRollbackAction = new ArrayList<>();

            final Runnable scenario = () -> {
                final Object springResource = TransactionSynchronizationManager.getResource(dataSource);
                assertEquals(inSpringTransaction, springResource != null);
                assertTrue(JdbcUtil.isSpringTransactionalUsed(dataSource));

                final IllegalStateException leak = assertThrows(IllegalStateException.class, () -> runOutsideRoute(dataSource, route, () -> {
                    assertEquals(false, JdbcUtil.isSpringTransactionalUsed(dataSource), "suspended while the command runs");
                    final SqlTransaction leaked = JdbcUtil.beginTransaction(dataSource);
                    try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, "INSERT INTO leak_item (name) VALUES (?)")) {
                        assertEquals(1, query.setString(1, "leaked").update());
                    }
                    leaked.context().addRollbackAction(() -> springUsedInRollbackAction.add(JdbcUtil.isSpringTransactionalUsed(dataSource)));
                }));
                assertTrue(leak.getMessage().contains("is opened but not closed"), leak.getMessage());

                assertEquals(List.of(false), springUsedInRollbackAction, "the leaked transaction's rollback action ran once, with Spring still suspended");

                assertTrue(JdbcUtil.isSpringTransactionalUsed(dataSource));
                assertSame(springResource, TransactionSynchronizationManager.getResource(dataSource));
            };

            if (inSpringTransaction) {
                new TransactionTemplate(SpringTestTransactions.manager(dataSource)).executeWithoutResult(status -> {
                    assertNotNull(((ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource)).getConnection());
                    scenario.run();
                });
            } else {
                scenario.run();
            }

            assertNull(TransactionSynchronizationManager.getResource(dataSource));
            assertEquals(List.of(), readLeakItemNames(keeper), "the leaked transaction's work was rolled back");
        }
    }

    @Test
    void springRollbackActionsAfterCompletionDrainsPendingBeginsAndStillCompletesOwnerAndActions() throws SQLException {
        final JdbcDataSource dsA1 = completionDataSource();
        final JdbcDataSource dsA2 = completionDataSource();
        final JdbcDataSource dsB = completionDataSource();

        try (Connection keeperA1 = dsA1.getConnection();
             Connection keeperA2 = dsA2.getConnection();
             Connection keeperB = dsB.getConnection()) {
            final DataSourceTransactionManager managerA1 = SpringTestTransactions.manager(dsA1);
            managerA1.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            final DataSourceTransactionManager managerA2 = SpringTestTransactions.manager(dsA2);
            managerA2.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);

            final AtomicInteger ownerBRollbackActionsRan = new AtomicInteger();
            final RuntimeException firstCancelFailure = new IllegalStateException("first-cancel");
            final OutOfMemoryError secondCancelVmError = new OutOfMemoryError("second-cancel-vm");

            new TransactionTemplate(managerA1).executeWithoutResult(statusA1 -> new TransactionTemplate(managerA2).executeWithoutResult(statusA2 -> {
                final Owner ownerA1 = SpringTransactionOwners.of(TransactionSynchronizationManager.getResource(dsA1));
                final Owner ownerA2 = SpringTransactionOwners.of(TransactionSynchronizationManager.getResource(dsA2));
                assertNotNull(ownerA1);
                assertNotNull(ownerA2);

                final SqlTransaction participantA1 = JdbcUtil.beginTransaction(dsA1);
                final SqlTransaction participantA2 = JdbcUtil.beginTransaction(dsA2);
                try {
                    // Build a tracked synchronization for ownerB on the current thread.
                    TransactionSynchronizationManager.initSynchronization();
                    final Object txB = new Object();
                    final Object holderB = new Object();
                    final Owner ownerB = SpringTransactionOwners.began(txB, holderB, () -> false, "txB");
                    final SpringRollbackActions actionsB = SpringRollbackActions.registerFirst(ownerB);
                    assertNotNull(actionsB);
                    TransactionSynchronizationManager.bindResource(dsB, holderB);

                    assertTrue(SpringRollbackActions.register(dsB, ownerBRollbackActionsRan::incrementAndGet));

                    final Object scope1 = new Object();
                    final Object scope2 = new Object();
                    final Object sp1 = new Object();
                    final Object sp2 = new Object();

                    // Pending begin #1 (older, cancelled second): throws VirtualMachineError.
                    participantA1.context().addRollbackAction(() -> {
                        throw secondCancelVmError;
                    });
                    SpringRollbackActions.preparingNestedScope(ownerA1, scope1);
                    actionsB.savepoint(sp1);
                    ownerA1.forEachParticipantLog(false, log -> log.runNewestFirstSinceNewestMark(null, e -> {
                        throw JdbcFailures.rethrow(e);
                    }));

                    // Pending begin #2 (newer, cancelled first): throws RuntimeException.
                    participantA2.context().addRollbackAction(() -> {
                        throw firstCancelFailure;
                    });
                    SpringRollbackActions.preparingNestedScope(ownerA2, scope2);
                    actionsB.savepoint(sp2);
                    ownerA2.forEachParticipantLog(false, log -> log.runNewestFirstSinceNewestMark(null, e -> {
                        throw JdbcFailures.rethrow(e);
                    }));

                    // afterCompletion must drain BOTH pending begins, still call ownerB.completed(),
                    // still run ownerB's rollback actions, and rethrow the VirtualMachineError with firstCancelFailure suppressed.
                    final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class,
                            () -> actionsB.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                    assertSame(secondCancelVmError, thrown);
                    assertTrue(List.of(thrown.getSuppressed()).contains(firstCancelFailure));
                    assertTrue(ownerB.isDeciding(), "owner.completed() must run even when cancelPendingBegin throws");
                    assertEquals(1, ownerBRollbackActionsRan.get(), "completeActions(status) must run even when cancelPendingBegin throws");
                } finally {
                    TransactionSynchronizationManager.unbindResourceIfPossible(dsB);
                    if (TransactionSynchronizationManager.isSynchronizationActive()) {
                        TransactionSynchronizationManager.clearSynchronization();
                    }
                    participantA2.commit();
                    participantA1.commit();
                }
            }));
        }
    }

    // ---- SpringRollbackActions synchronization unit tests ----

    @Nested
    class RollbackActionsSynchronizationTest {
        private final Owner owner = new Owner(() -> false, "outer");
        private final Object source = new Object();
        private final List<String> calls = new ArrayList<>();
        private SpringRollbackActions actions;

        @BeforeEach
        void startSynchronization() {
            TransactionSynchronizationManager.initSynchronization();
            actions = SpringRollbackActions.registerFirst(owner);
        }

        @AfterEach
        void clearSynchronization() {
            TransactionSynchronizationManager.clearSynchronization();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void nestedActionsWaitForTheOutcomeOfTheHeldSavepoint(final boolean rolledBack) {
            final Object held = new Object();
            final Object manual = new Object();
            final AbstractTransactionStatus scope = holding(held);
            onRollback("outer");
            SpringRollbackActions.preparingNestedScope(owner, scope);
            actions.savepoint(held);
            onRollback("before manual");
            actions.savepoint(manual);
            onRollback("after manual");
            SpringRollbackActions.nestedScopeStarted(owner, scope, true);

            actions.savepointRollback(manual);
            assertEquals(List.of("after manual"), calls);
            if (rolledBack) {
                actions.savepointRollback(held);
                assertEquals(List.of("after manual"), calls);
                actions.nestedScopeRolledBack(scope);
                assertEquals(List.of("after manual", "before manual"), calls);
            } else {
                actions.nestedScopeCompleted(scope);
                assertEquals(List.of("after manual"), calls);
            }

            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("after manual", "before manual", "outer"), calls);
        }

        @Test
        void nestedRollbackDefersAWarningErrorUntilCompletion() {
            final Object held = new Object();
            final var scope = holding(held);
            final var actionFailure = new IllegalStateException("ID setter");
            onRollback("outer");
            SpringRollbackActions.preparingNestedScope(owner, scope);
            actions.savepoint(held);
            onRollback("first");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw actionFailure;
            }));
            SpringRollbackActions.nestedScopeStarted(owner, scope, true);
            actions.savepointRollback(held);

            final AtomicInteger warnings = new AtomicInteger();
            final var diagnostic = new AssertionError("warning");
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "rolled back to a savepoint", warnings, () -> diagnostic,
                    () -> actions.nestedScopeRolledBack(scope));

            assertEquals(1, warnings.get());
            assertEquals(List.of("first"), calls);
            assertSame(diagnostic, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
            assertEquals(List.of(actionFailure), List.of(diagnostic.getSuppressed()));
            assertEquals(List.of("first", "outer"), calls);
        }

        @Test
        void anUnrecognizedHeldSavepointLeavesManualSavepointsIndependent() {
            final Object first = new Object();
            final var scope = holding(new Object());
            SpringRollbackActions.preparingNestedScope(owner, scope);
            actions.savepoint(first);
            onRollback("first");
            actions.savepoint(new Object());
            onRollback("second");
            SpringRollbackActions.nestedScopeStarted(owner, scope, true);

            actions.nestedScopeRolledBack(scope);
            assertTrue(calls.isEmpty());
            actions.savepointRollback(first);
            assertEquals(List.of("second", "first"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        }

        @Test
        void savepointCandidateHeldByUnwrapsErrorAndRestoresInterrupt() {
            final Owner trackedOwner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
            try {
                // Error case: two savepoints observed -> ambiguous begin -> invokes AbstractTransactionStatus.getSavepoint().
                final AssertionError spError = new AssertionError("getSavepoint-error");
                final AbstractTransactionStatus errorScope = new AbstractTransactionStatus() {
                    @Override
                    public boolean isNewTransaction() {
                        return false;
                    }

                    @Override
                    protected Object getSavepoint() {
                        throw spError;
                    }
                };

                SpringRollbackActions.preparingNestedScope(trackedOwner, errorScope);
                actions.savepoint(new Object());
                actions.savepoint(new Object());

                assertSame(spError, assertThrows(AssertionError.class, () -> SpringRollbackActions.nestedScopeStarted(trackedOwner, errorScope, true)));

                // InterruptedException case
                final AbstractTransactionStatus interruptedScope = new AbstractTransactionStatus() {
                    @Override
                    public boolean isNewTransaction() {
                        return false;
                    }

                    @Override
                    protected Object getSavepoint() {
                        return sneakyThrow(new InterruptedException("getSavepoint-interrupted"));
                    }
                };

                SpringRollbackActions.preparingNestedScope(trackedOwner, interruptedScope);
                actions.savepoint(new Object());
                actions.savepoint(new Object());

                SpringRollbackActions.nestedScopeStarted(trackedOwner, interruptedScope, true);
                assertTrue(Thread.interrupted(), "interrupt flag must be restored in SavepointCandidate.heldBy");
            } finally {
                trackedOwner.completed();
                Thread.interrupted();
            }
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable, R> R sneakyThrow(final Throwable t) throws E {
            throw (E) t;
        }

        @Test
        void abandonedNestedBeginsCancelReservationsOnCompletion() {
            final var participant = new Owner(() -> false, "participant");
            final Object scope = new Object();
            SpringRollbackActions.preparingNestedScope(participant, scope);
            actions.savepoint(new Object());
            actions.savepoint(new Object());
            final List<Object> pending = participant.activeUnsynchronizedNestedEntries();
            assertEquals(2, pending.size());

            onRollback("outer");
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("outer"), calls);
            assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
            for (final Object entry : pending) {
                assertTrue(((RollbackActionLog.SavepointReservation) entry).isObsolete());
            }
        }

        @Test
        void nextSavepointCancelsAnAbandonedNestedBeginBeforeRecordingNewWork() throws ReflectiveOperationException {
            final var participant = new Owner(() -> false, "participant");
            final Object scope = new Object();
            SpringRollbackActions.preparingNestedScope(participant, scope);
            actions.savepoint(new Object());
            final var reservation = (RollbackActionLog.SavepointReservation) participant.activeUnsynchronizedNestedEntries().getFirst();
            assertFalse(reservation.isObsolete());

            pendingScope().clear();
            final Object manual = new Object();
            actions.savepoint(manual);
            assertTrue(reservation.isObsolete());
            assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
            onRollback("manual");
            actions.savepointRollback(manual);
            assertEquals(List.of("manual"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            Reference.reachabilityFence(scope);
        }

        @Test
        void abandonedEnclosingBeginDoesNotReserveTheLiveInnerSavepoint() throws ReflectiveOperationException {
            final var participant = new Owner(() -> false, "participant");
            final Object outer = new Object();
            final Object inner = new Object();
            SpringRollbackActions.preparingNestedScope(participant, outer);
            final Reference<?> enclosing = pendingScope();
            SpringRollbackActions.preparingNestedScope(participant, inner);
            enclosing.clear();
            actions.savepoint(new Object());

            assertEquals(1, participant.activeUnsynchronizedNestedEntries().size());
            SpringRollbackActions.nestedScopeStarted(participant, inner, true);
            actions.savepoint(new Object());
            assertEquals(List.of(inner), participant.activeUnsynchronizedNestedEntries());
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            Reference.reachabilityFence(outer);
        }

        @Test
        void nestedParticipantKeepsOnlyItsOwnConfirmedScopeWhenBeginsOverlap() {
            final var participant = new Owner(() -> false, "participant");
            final Object outer = new Object();
            final Object inner = new Object();
            SpringRollbackActions.preparingNestedScope(participant, outer);
            actions.savepoint(new Object());
            SpringRollbackActions.preparingNestedScope(participant, inner);
            actions.savepoint(new Object());

            SpringRollbackActions.nestedScopeStarted(participant, inner, true);
            final List<Object> entries = participant.activeUnsynchronizedNestedEntries();
            assertEquals(2, entries.size());
            assertSame(inner, entries.getLast());
            SpringRollbackActions.nestedScopeStarted(participant, outer, true);
            assertEquals(List.of(outer, inner), participant.activeUnsynchronizedNestedEntries());
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        }

        @Test
        void finishingAnEnclosingBeginDiscardsUnfinishedInnerReservations() {
            final var participant = new Owner(() -> false, "participant");
            final Object outer = new Object();
            final Object inner = new Object();
            SpringRollbackActions.preparingNestedScope(participant, outer);
            SpringRollbackActions.preparingNestedScope(participant, inner);
            actions.savepoint(new Object());
            assertEquals(2, participant.activeUnsynchronizedNestedEntries().size());

            SpringRollbackActions.nestedScopeStarted(participant, outer, false);
            assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
            SpringRollbackActions.nestedScopeStarted(participant, inner, true);
            assertEquals(List.of(inner), participant.activeUnsynchronizedNestedEntries());
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        }

        @Test
        void failedSavepointDiscardStillCancelsTheOtherOwnersReservation() {
            actions.suspend();
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            final var observer = SpringRollbackActions.registerFirst(new Owner(() -> false, "observer"));
            final var participant = new Owner(() -> false, "participant");
            final Object outer = new Object();
            final Object inner = new Object();
            final var discardFailure = new IllegalStateException("discard");
            final var cancelFailure = new IllegalArgumentException("cancel");

            SpringRollbackActions.preparingNestedScope(owner, outer);
            SpringRollbackActions.preparingNestedScope(participant, inner);
            try (var marks = mockConstruction(RollbackActionLog.SavepointMark.class, (mark, context) -> doThrow(discardFailure).when(mark).discard())) {
                observer.savepoint(new Object());
            }
            final var reservation = (RollbackActionLog.SavepointReservation) participant.activeUnsynchronizedNestedEntries().getFirst();
            reservation.onCancellation(() -> {
                calls.add("cancel");
                throw cancelFailure;
            });

            assertSame(discardFailure, assertThrows(IllegalStateException.class, () -> SpringRollbackActions.nestedScopeStarted(owner, outer, false)));
            assertEquals(List.of(cancelFailure), List.of(discardFailure.getSuppressed()));
            assertTrue(reservation.isObsolete());
            assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
            observer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            resumeOuterTransaction();
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("cancel"), calls);
            Reference.reachabilityFence(inner);
        }

        @Test
        void cancelledReservationsDetachBeforeCallbacksAndRetainBothFailures() {
            final var participant = new Owner(() -> false, "participant");
            final Object scope = new Object();
            SpringRollbackActions.preparingNestedScope(participant, scope);
            actions.savepoint(new Object());
            actions.savepoint(new Object());
            final List<Object> pending = participant.activeUnsynchronizedNestedEntries();
            assertEquals(2, pending.size());
            final var earlier = (RollbackActionLog.SavepointReservation) pending.getFirst();
            final var later = (RollbackActionLog.SavepointReservation) pending.getLast();
            final var latestFailure = new IllegalStateException("latest reservation");
            final var earlierFailure = new IllegalArgumentException("earlier reservation");
            later.onCancellation(() -> {
                assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
                calls.add("later");
                throw latestFailure;
            });
            earlier.onCancellation(() -> {
                calls.add("earlier");
                throw earlierFailure;
            });
            earlier.onCancellation(() -> calls.add("last callback"));

            assertSame(latestFailure, assertThrows(IllegalStateException.class, () -> SpringRollbackActions.nestedScopeStarted(participant, scope, false)));
            assertEquals(List.of(earlierFailure), List.of(latestFailure.getSuppressed()));
            assertTrue(earlier.isObsolete());
            assertTrue(later.isObsolete());
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("later", "earlier", "last callback"), calls);
        }

        @Test
        void onlyAnActualCompletingSynchronizationReportsCompletion() {
            assertFalse(actions.completing);

            actions.afterCommit();
            assertTrue(actions.completing);
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            assertTrue(actions.completing);
        }

        @Test
        void missingCallbacksAndNullSavepointsDoNotConsumeOuterActions() {
            final Object scope = new Object();
            actions.nestedScopeRolledBack(scope);
            actions.nestedScopeCompleted(scope);
            onRollback("outer");
            SpringRollbackActions.preparingNestedScope(owner, scope);
            actions.savepoint(null);
            actions.savepointRollback(null);
            SpringRollbackActions.nestedScopeStarted(owner, scope, true);
            actions.nestedScopeRolledBack(scope);
            actions.savepointRollback(new Object());

            assertTrue(calls.isEmpty());
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("outer"), calls);
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void commitActionsRunOnceAndReportErrorsAfterAllCallbacks(final boolean afterCommitInvoked) {
            final AssertionError first = new AssertionError("first");
            final AssertionError second = new AssertionError("second");
            final Object key = new Object();
            assertTrue(SpringRollbackActions.registerCommitAction(source, key, () -> {
                calls.add("first");
                throw first;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, key, () -> calls.add("duplicate")));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                calls.add("second");
                throw second;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));
            onRollback("rollback");

            if (afterCommitInvoked) {
                actions.afterCommit();
                assertEquals(List.of("first", "second", "last"), calls);
            }

            assertSame(first, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
            assertEquals(List.of(second), List.of(first.getSuppressed()));
            assertEquals(List.of("first", "second", "last"), calls);
            assertTrue(owner.isDeciding());
            assertFalse(SpringRollbackActions.register(source, () -> calls.add("late rollback")));
            assertFalse(SpringRollbackActions.registerCommitAction(source, key, () -> calls.add("late commit")));
        }

        @Test
        void suspendedOwnerReceivesOnlyItsHeldSavepointsFromTheObservingTransaction() {
            onRollback("outer");
            actions.suspend();
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            final var observer = SpringRollbackActions.registerFirst(new Owner(() -> false, "observer"));
            final Object held = new Object();
            final var outer = holding(held);
            final Object inner = new Object();

            SpringRollbackActions.preparingNestedScope(owner, outer);
            observer.savepoint(held);
            observer.savepoint(new Object());
            SpringRollbackActions.preparingNestedScope(owner, inner);
            observer.savepoint(new Object());
            SpringRollbackActions.nestedScopeStarted(owner, inner, true);
            SpringRollbackActions.nestedScopeStarted(owner, outer, true);
            onRollback("observer");
            observer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("observer"), calls);

            resumeOuterTransaction();
            onRollback("inner");
            actions.nestedScopeRolledBack(inner);
            assertEquals(List.of("observer", "inner"), calls);
            onRollback("after inner");
            actions.nestedScopeRolledBack(outer);
            assertEquals(List.of("observer", "inner", "after inner"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("observer", "inner", "after inner", "outer"), calls);
        }

        @Test
        void registerFirstPromotesAnExistingSynchronizationWithoutDuplicatingIt() {
            final TransactionSynchronization earlier = new TransactionSynchronization() {
                @Override
                public int getOrder() {
                    return actions.getOrder();
                }
            };
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.registerSynchronization(earlier);
            TransactionSynchronizationManager.registerSynchronization(actions);

            assertSame(actions, SpringRollbackActions.registerFirst(owner));
            assertEquals(List.of(actions, earlier), TransactionSynchronizationManager.getSynchronizations());
        }

        @Test
        void nonFatalSavepointAndRollbackFailuresLeaveOlderActionsRunnable() {
            onRollback("outer");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw new IllegalStateException("outer failure");
            }));
            final Object savepoint = new Object();
            actions.savepoint(savepoint);
            onRollback("inner");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw new IllegalStateException("inner failure");
            }));

            actions.savepointRollback(savepoint);
            assertEquals(List.of("inner"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("inner", "outer"), calls);
        }

        @Test
        void nonFatalCommitFailureDoesNotSkipOrRepeatRemainingCallbacks() {
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                calls.add("first");
                throw new IllegalStateException("failed callback");
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("second")));

            actions.afterCommit();
            assertEquals(List.of("first", "second"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            assertEquals(List.of("first", "second"), calls);
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void warningFailureCannotSkipCacheInvalidationsOrReplaceACommitActionError(final boolean committed) {
            final IllegalStateException action = new IllegalStateException("first invalidation");
            final AssertionError diagnostic = new AssertionError("failed appender");
            final AssertionError later = new AssertionError("later invalidation");
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                throw action;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                calls.add("second");
                throw later;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

            try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
                if (committed) {
                    actions.afterCommit();
                }
                final int status = committed ? TransactionSynchronization.STATUS_COMMITTED : TransactionSynchronization.STATUS_UNKNOWN;
                assertSame(later, assertThrows(AssertionError.class, () -> actions.afterCompletion(status)));
            }

            assertEquals(List.of("second", "last"), calls);
            assertEquals(List.of(diagnostic), List.of(later.getSuppressed()));
            assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
        }

        @Test
        void warningFailureAfterMarkingRollbackOnlyIsReportedAsAnActionFailure() {
            final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
            final IllegalStateException action = new IllegalStateException("ID setter");
            final AssertionError diagnostic = new AssertionError("failed appender");
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                onRollback("remaining");
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw action;
                }));
                try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                    util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
                    assertSame(diagnostic, SpringRollbackActions.markRollbackOnly(source));
                }
                assertTrue(holder.isRollbackOnly());
                assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
                actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                assertEquals(List.of("remaining"), calls);
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        @Test
        void manualSavepointWarningFailureIsDeferredUntilAfterTheActualRollback() {
            final Object savepoint = new Object();
            final IllegalStateException action = new IllegalStateException("ID setter");
            final AssertionError diagnostic = new AssertionError("failed appender");
            onRollback("outer");
            actions.savepoint(savepoint);
            onRollback("inner");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw action;
            }));

            try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
                actions.savepointRollback(savepoint);
            }
            assertEquals(List.of("inner"), calls);
            assertSame(diagnostic, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
            assertEquals(List.of("inner", "outer"), calls);
            assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
        }

        @Test
        void unknownOutcomeRunsCommitCallbacksAndOnlyRollsBackMarkedResources() {
            final Object other = new Object();
            final Object unbound = new Object();
            final ConnectionHolder marked = new ConnectionHolder(mock(Connection.class));
            marked.setRollbackOnly();
            TransactionSynchronizationManager.bindResource(source, marked);
            TransactionSynchronizationManager.bindResource(other, new ConnectionHolder(mock(Connection.class)));
            try {
                onRollback("first");
                assertTrue(SpringRollbackActions.register(other, () -> calls.add("unmarked")));
                assertTrue(SpringRollbackActions.register(unbound, () -> calls.add("unbound")));
                onRollback("second");
                assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("commit")));

                actions.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);

                assertEquals(List.of("commit", "second", "first"), calls);
                assertFalse(SpringRollbackActions.register(source, () -> calls.add("late")));
            } finally {
                TransactionSynchronizationManager.unbindResource(other);
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        @Test
        void markingRollbackOnlyReportsOnlyErrorsAndRunsRemainingActions() {
            final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
            final AssertionError failure = new AssertionError("rollback callback");
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                onRollback("last");
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw failure;
                }));
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw new IllegalStateException("non-fatal callback");
                }));

                assertSame(failure, SpringRollbackActions.markRollbackOnly(source));
                assertTrue(holder.isRollbackOnly());
                assertEquals(List.of("last"), calls);
                actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                assertEquals(List.of("last"), calls);
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        @Test
        void failureToCompleteTheOwnerDoesNotSkipCallbacksOrHideAFatalCallbackFailure() {
            final var failingOwner = mock(Owner.class);
            final var ownerFailure = new IllegalStateException("owner completion");
            final var callbackFailure = new StackOverflowError("commit callback");
            doThrow(ownerFailure).when(failingOwner).completed();
            assertSame(actions, SpringRollbackActions.registerFirst(failingOwner));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                throw callbackFailure;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

            assertSame(callbackFailure, assertThrows(StackOverflowError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
            assertEquals(List.of(ownerFailure), List.of(callbackFailure.getSuppressed()));
            assertEquals(List.of("last"), calls);
        }

        @Test
        void commitReportsTheFirstVmErrorAfterRunningAllCallbacks() {
            final var ordinary = new AssertionError("first action");
            final var fatal = new InternalError("second action");
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                throw ordinary;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
                throw fatal;
            }));
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

            actions.afterCommit();
            assertEquals(List.of("last"), calls);
            assertSame(fatal, assertThrows(InternalError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
            assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()));
        }

        @Test
        void rollbackOnlyMarkReportsTheFirstVmErrorAfterRunningAllCallbacks() {
            final var ordinary = new AssertionError("first undo");
            final var fatal = new InternalError("second undo");
            final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                onRollback("last");
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw fatal;
                }));
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw ordinary;
                }));

                assertSame(fatal, SpringRollbackActions.markRollbackOnly(source));
                assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()));
                assertTrue(holder.isRollbackOnly());
                assertEquals(List.of("last"), calls);
                actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                assertEquals(List.of("last"), calls);
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void rollbackDefersVmErrorUntilCompletionEvenAtASavepoint(final boolean savepoint) {
            final var fatal = new InternalError("rollback action");
            final Object point = new Object();
            if (savepoint) {
                actions.savepoint(point);
            }
            onRollback("last");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw fatal;
            }));

            if (savepoint) {
                actions.savepointRollback(point);
                assertEquals(List.of("last"), calls);
            }
            assertSame(fatal, assertThrows(InternalError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
            assertEquals(List.of("last"), calls);
        }

        @ParameterizedTest
        @ValueSource(strings = { "rolledBack", "unknownOutcome", "manualSavepoint", "nestedScope" })
        void rollbackPropagatesAnOrdinaryActionErrorAfterTheRemainingActions(final String path) {
            final var failure = new AssertionError("ID setter");
            final Object held = new Object();
            final var scope = holding(held);
            final boolean unknownOutcome = "unknownOutcome".equals(path);
            if (unknownOutcome) {
                final ConnectionHolder marked = new ConnectionHolder(mock(Connection.class), true);
                marked.setRollbackOnly();
                TransactionSynchronizationManager.bindResource(source, marked);
            }
            try {
                onRollback("outer");
                if ("nestedScope".equals(path)) {
                    SpringRollbackActions.preparingNestedScope(owner, scope);
                }
                if (path.endsWith("Savepoint") || "nestedScope".equals(path)) {
                    actions.savepoint(held);
                }
                onRollback("first");
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw failure;
                }));
                assertTrue(SpringRollbackActions.register(source, () -> {
                    throw new IllegalStateException("logged only");
                }));
                onRollback("last");

                if ("manualSavepoint".equals(path)) {
                    actions.savepointRollback(held);
                    assertEquals(List.of("last", "first"), calls);
                } else if ("nestedScope".equals(path)) {
                    SpringRollbackActions.nestedScopeStarted(owner, scope, true);
                    actions.savepointRollback(held);
                    assertTrue(calls.isEmpty());
                    actions.nestedScopeRolledBack(scope);
                    assertEquals(List.of("last", "first"), calls);
                }

                final int status = unknownOutcome ? TransactionSynchronization.STATUS_UNKNOWN : TransactionSynchronization.STATUS_ROLLED_BACK;
                assertSame(failure, assertThrows(AssertionError.class, () -> actions.afterCompletion(status)));
                assertEquals(0, failure.getSuppressed().length);
                assertEquals(List.of("last", "first", "outer"), calls);
            } finally {
                if (unknownOutcome) {
                    TransactionSynchronizationManager.unbindResource(source);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void theFirstOrdinaryRollbackActionErrorIsPrimaryUnlessAVmErrorFollows(final boolean fatalLater) {
            final var first = new AssertionError("newest undo");
            final Error later = fatalLater ? new InternalError("oldest undo") : new NoClassDefFoundError("oldest undo");
            final Object point = new Object();
            assertTrue(SpringRollbackActions.register(source, () -> {
                calls.add("oldest");
                throw later;
            }));
            actions.savepoint(point);
            onRollback("middle");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw first;
            }));

            actions.savepointRollback(point);
            assertEquals(List.of("middle"), calls);

            final Error thrown = assertThrows(Error.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertEquals(List.of("middle", "oldest"), calls);
            if (fatalLater) {
                assertSame(later, thrown);
                assertEquals(List.of(first), List.of(later.getSuppressed()));
            } else {
                assertSame(first, thrown);
                assertEquals(List.of(later), List.of(first.getSuppressed()));
            }
        }

        @Test
        void unsynchronizedNestedRollbackThrowsAnOrdinaryActionErrorAfterTheRemainingActions() {
            final var log = new RollbackActionLog();
            final Object nested = new Object();
            final var failure = new AssertionError("ID setter");
            log.add(() -> calls.add("outer"));
            log.mark(nested);
            log.add(() -> calls.add("first"));
            log.add(() -> {
                throw failure;
            });
            log.add(() -> {
                throw new IllegalStateException("logged only");
            });
            log.add(() -> calls.add("last"));

            assertSame(failure, assertThrows(AssertionError.class, () -> log.completeNestedRollback(nested, SpringRollbackActions::logSavepointFailure)));
            assertEquals(0, failure.getSuppressed().length);
            assertEquals(List.of("last", "first"), calls);
        }

        private Reference<?> pendingScope() throws ReflectiveOperationException {
            final var head = SpringRollbackActions.class.getDeclaredField("nestedBegin");
            head.setAccessible(true);
            final Object begin = head.get(actions);
            final var scope = begin.getClass().getDeclaredField("scope");
            scope.setAccessible(true);
            return (Reference<?>) scope.get(begin);
        }

        private void resumeOuterTransaction() {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.registerSynchronization(actions);
            actions.resume();
        }

        private void onRollback(final String action) {
            assertTrue(SpringRollbackActions.register(source, () -> calls.add(action)));
        }

        private static AbstractTransactionStatus holding(final Object savepoint) {
            return new AbstractTransactionStatus() {
                @Override
                public boolean isNewTransaction() {
                    return false;
                }

                @Override
                protected Object getSavepoint() {
                    return savepoint;
                }
            };
        }
    }

    // ---- Shared helpers ----

    private static JdbcDataSource completionDataSource() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:completion_safety_" + UUID.randomUUID());
        return ds;
    }

    private static JdbcDataSource scopeLifecycleDataSource() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:scope_lifecycle_" + UUID.randomUUID());
        return ds;
    }

    private static DataSourceTransactionManager trackedManager(final JdbcDataSource ds, final boolean tracked) {
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
        if (tracked) {
            SpringTransactionTracker.register(manager);
        }
        return manager;
    }

    private static DaoCacheTransactionTest.CachedItemDao cachedDao(final DataSource ds) {
        return JdbcUtil.createDao(DaoCacheTransactionTest.CachedItemDao.class, ds,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
    }

    private static void initializeCacheTable(final Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE cache_tx_item (id BIGINT PRIMARY KEY, name VARCHAR(20))");
            statement.execute("INSERT INTO cache_tx_item VALUES (1, 'initial')");
        }
    }

    private static int countCacheTable(final Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM cache_tx_item")) {
            result.next();
            return result.getInt(1);
        }
    }

    private static void insertCached(final DaoCacheTransactionTest.CachedItemDao dao, final long id) {
        try {
            dao.addItem(id);
        } catch (final SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void initializeItemTable(final Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE item(id INT PRIMARY KEY)");
        }
    }

    private static void writeItem(final JdbcDataSource ds, final int id) {
        try {
            JdbcUtil.executeUpdate(ds, "INSERT INTO item VALUES (?)", id);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static int countItemTable(final Connection c) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM item")) {
            r.next();
            return r.getInt(1);
        }
    }

    private static List<Integer> readSimpleItemIds(final Connection connection) {
        try {
            return JdbcUtil.prepareQuery(connection, "SELECT id FROM items ORDER BY id").list(Integer.class);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static void insertSimpleItem(final DataSource ds, final int id) {
        try {
            JdbcUtil.executeUpdate(ds, "INSERT INTO items VALUES (?)", id);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static void runOutsideRoute(final DataSource dataSource, final String route, final Throwables.Runnable<SQLException> command) throws SQLException {
        if (route.startsWith("JdbcUtil")) {
            JdbcUtil.runOutsideTransaction(dataSource, command);
            return;
        }

        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource);
        try {
            outer.runOutsideTransaction(command);
        } finally {
            outer.commit();
        }
    }

    private static List<String> readLeakItemNames(final Connection keeper) {
        final List<String> names = new ArrayList<>();
        try (Statement statement = keeper.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT name FROM leak_item ORDER BY id")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        } catch (final SQLException e) {
            throw new IllegalStateException(e);
        }
        return names;
    }

    private static void capture(final AtomicReference<Throwable> failure, final Throwables.Runnable<? extends Exception> action) {
        try {
            action.run();
        } catch (final Throwable ex) {
            failure.compareAndSet(null, ex);
        }
    }
}
