package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.DefaultTransactionStatus;

@Tag("base-test")
class SpringTransactionTrackerTest {

    @Test
    void register_validatesEveryManagerBeforeChangingAnyListeners() {
        final ConfigurableTransactionManager manager = mock(ConfigurableTransactionManager.class);

        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register((ConfigurableTransactionManager[]) null));
        assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.register(manager, null));
        verifyNoInteractions(manager);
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
}
