package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.DefaultTransactionDefinition;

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
}
