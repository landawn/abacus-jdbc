package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.util.Throwables;

/**
 * Spring binds one connection holder under a data source and every {@link InfrastructureProxy} alias of it. Work run outside
 * the Spring transaction on one of these keys (an explicit {@code callOutsideTransaction} suspension, or
 * {@code runIgnoringSpringTransaction}) must not join that transaction through the other key.
 */
@Tag("2025")
class SpringSuspensionThroughInfrastructureProxyAliasTest {

    private static final class SpringAlias extends DelegatingDataSource implements InfrastructureProxy {
        SpringAlias(final DataSource target) {
            super(target);
        }

        @Override
        public Object getWrappedObject() {
            return getTargetDataSource();
        }
    }

    private static List<Integer> readIds(final Connection connection) {
        try {
            return JdbcUtil.prepareQuery(connection, "SELECT id FROM items ORDER BY id").list(Integer.class);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static void insert(final DataSource ds, final int id) {
        try {
            JdbcUtil.executeUpdate(ds, "INSERT INTO items VALUES (?)", id);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    // "target": callOutsideTransaction(target) and work through the alias; "alias": the reverse; "ignoring":
    // runIgnoringSpringTransaction and work through the alias. Row 1 is written in the Spring transaction, which is rolled back.
    // Row 2, written outside it, must survive: joining the Spring transaction through the other key rolled it back as well.
    // Row 3 is written in a new (REQUIRES_NEW) Spring transaction inside the suspension: its own holder is still joined.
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
                insert(db, 1);

                final Throwables.Runnable<RuntimeException> outside = () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(suspended));
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(other));
                    insert(other, 2);
                    assertEquals(List.of(2), readIds(observer));

                    if (!"ignoring".equals(suspendedKey)) {
                        requiresNew.executeWithoutResult(inner -> {
                            assertNotSame(holder, TransactionSynchronizationManager.getResource(db));
                            assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                            insert(other, 3);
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

            assertEquals(List.of(2), readIds(observer));
        }

        assertFalse(TransactionSynchronizationManager.hasResource(db));
    }
}
