package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import com.landawn.abacus.jdbc.DaoImplRequiresNewRoutingAndJoinHelperRulesTest.Row;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

@org.junit.jupiter.api.Tag("2025")
class DaoGeneratedIdRollbackTest {
    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    interface GeneratedDao extends CrudDao<Row, Long, GeneratedDao> {
        @Override
        default Long generateId() {
            return 77L;
        }
    }

    private final JdbcDataSource source = new JdbcDataSource();
    private final DefaultTransactionDefinition nested = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED);
    private Connection connection;
    private GeneratedDao dao;

    @BeforeEach
    void open() throws SQLException {
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        connection = source.getConnection();
        JdbcUtil.executeUpdate(connection, "CREATE TABLE rn_row (id BIGINT PRIMARY KEY)");
        dao = JdbcUtil.createDao(GeneratedDao.class, source);
    }

    @AfterEach
    void close() throws SQLException {
        connection.close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void failedInsertCannotClaimALaterApplicationId(final int batchSize) throws SQLException {
        JdbcUtil.executeUpdate(connection, "INSERT INTO rn_row VALUES (77)");
        final Row row = new Row();
        try (SqlTransaction ignored = JdbcUtil.beginTransaction(source)) {
            assertThrows(SQLException.class, () -> {
                if (batchSize == 0) {
                    dao.insert(row);
                } else {
                    dao.batchInsert(batchSize == 1 ? List.of(row) : List.of(row, new Row()), batchSize);
                }
            });
            assertEquals(0L, row.getId());
            row.setId(77L);
        }
        assertEquals(77L, row.getId());
    }

    private DataSourceTransactionManager manager() {
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        SpringTransactionTracker.register(manager);
        return manager;
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void nestedRollbackSurvivesChangeOfSynchronization(final boolean suspendAtBegin) throws SQLException {
        final DataSourceTransactionManager manager = manager();
        final JdbcDataSource second = new JdbcDataSource();
        second.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final DataSourceTransactionManager other = new DataSourceTransactionManager(second);
        other.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        final var suspend = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        final var outer = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            final var before = suspendAtBegin ? other.getTransaction(suspend) : null;
            final var scope = manager.getTransaction(nested);
            if (before != null) {
                other.commit(before);
            }
            final Row row = new Row();
            dao.insert(row);
            assertEquals(77L, row.getId());
            final var after = suspendAtBegin ? null : other.getTransaction(suspend);
            try {
                manager.rollback(scope);
            } finally {
                if (after != null) {
                    other.commit(after);
                }
            }
            assertEquals(0, dao.count(Filters.gt("id", 0)));
            assertEquals(0L, row.getId());
        } finally {
            manager.rollback(outer);
        }
    }

    @Test
    void abortedReentrantBeginDoesNotStealManualSavepoint() throws SQLException {
        final DataSourceTransactionManager manager = manager();
        final var outer = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            final var listener = new TransactionExecutionListener() {
                Object manual;
                TransactionExecution aborted;

                @Override
                public void beforeBegin(final TransactionExecution status) {
                    if (!status.isNested()) {
                        return;
                    }
                    if (manual != null) {
                        aborted = status;
                        throw new IllegalStateException("abort");
                    }
                    manual = outer.createSavepoint();
                    assertThrows(IllegalStateException.class, () -> manager.getTransaction(nested));
                }
            };
            manager.addListener(listener);
            final var scope = manager.getTransaction(nested);
            final Row row = new Row();
            dao.insert(row);
            manager.commit(scope);
            assertEquals(77L, row.getId());
            outer.rollbackToSavepoint(listener.manual);
            assertEquals(0, dao.count(Filters.gt("id", 0)));
            assertEquals(0L, row.getId());
            java.lang.ref.Reference.reachabilityFence(listener.aborted);
        } finally {
            manager.rollback(outer);
        }
    }
}
