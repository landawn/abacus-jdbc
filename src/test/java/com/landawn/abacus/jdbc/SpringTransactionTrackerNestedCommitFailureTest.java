package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

/**
 * A nested scope whose commit fails before its savepoint is released or rolled back: Spring reports a clean rollback of the
 * nested status without rolling back to the savepoint, so the generated IDs of its inserts must follow the enclosing
 * transaction's outcome.
 */
@Tag("integration")
class SpringTransactionTrackerNestedCommitFailureTest extends TestBase {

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

    private final JdbcDataSource source = new JdbcDataSource();
    private Connection connection;
    private NestedRowDao dao;

    @BeforeEach
    void open() throws SQLException {
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        connection = source.getConnection();
        JdbcUtil.executeUpdate(connection, "CREATE TABLE tracker_nested_row (id BIGINT PRIMARY KEY)");
        dao = JdbcUtil.createDao(NestedRowDao.class, source);
    }

    @AfterEach
    void close() throws SQLException {
        connection.close();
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

    @Test
    void failedNestedCommitKeepsIdsOfWorkTheEnclosingTransactionCommits() throws SQLException {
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

    @Test
    void failedNestedCommitRestoresIdsWhenTheEnclosingTransactionRollsBack() throws SQLException {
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

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedSavepointReleaseWithDefaultRollbackOnCommitFailureReleasesNestedMark(final boolean synchronizedMode) throws SQLException {
        final AtomicBoolean failRelease = new AtomicBoolean(true);
        final DataSource proxied = proxyFailingSavepointOperation(source, failRelease, new AtomicBoolean(false));
        final NestedRowDao proxiedDao = JdbcUtil.createDao(NestedRowDao.class, proxied);
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(proxied);
        manager.setRollbackOnCommitFailure(false);
        if (!synchronizedMode) {
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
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

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedSavepointRollbackReleasesNestedMark(final boolean synchronizedMode) throws SQLException {
        final AtomicBoolean failRollback = new AtomicBoolean(true);
        final DataSource proxied = proxyFailingSavepointOperation(source, new AtomicBoolean(false), failRollback);
        final NestedRowDao proxiedDao = JdbcUtil.createDao(NestedRowDao.class, proxied);
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(proxied);
        if (!synchronizedMode) {
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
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
