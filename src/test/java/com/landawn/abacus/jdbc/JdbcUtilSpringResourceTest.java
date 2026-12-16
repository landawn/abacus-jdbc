package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.datasource.ConnectionHandle;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityTransaction;

@Tag("base-test")
class JdbcUtilSpringResourceTest {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void getConnection_balancesSpringRequestsWhenSynchronizationOrderingFails(final boolean interrupted) throws SQLException {
        final ConnectionHolder holder = new ConnectionHolder(connection, true);
        holder.setSynchronizedWithTransaction(true);
        final AssertionError failure = new AssertionError("application synchronization");
        TransactionSynchronizationManager.bindResource(source, holder);
        TransactionSynchronizationManager.initSynchronization();
        try {
            // Spring consults the user-defined order only when it has to sort multiple synchronizations.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public int getOrder() {
                    if (interrupted) {
                        throw new UncheckedInterruptedException(new InterruptedException());
                    }
                    throw failure;
                }
            });
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            });

            if (interrupted) {
                final Connection borrowed = JdbcUtil.getConnection(source);
                try {
                    assertSame(connection, borrowed);
                    assertTrue(Thread.interrupted());
                } finally {
                    JdbcUtil.releaseConnection(borrowed, source);
                }
            } else {
                assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.getConnection(source)));
            }
            assertFalse(holder.isOpen());
            verify(connection, never()).close();
        } finally {
            Thread.interrupted();
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void suspendSpringTransactional_nestedResourcesAreSuspendedAndRestoredByIdentity() {
        final ConnectionHolder first = new ConnectionHolder(connection);
        final ConnectionHolder second = new ConnectionHolder(mock(Connection.class));
        TransactionSynchronizationManager.bindResource(source, first);
        try {
            assertSame(source, JdbcUtil.suspendSpringTransactional(source));
            try {
                assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
                assertNull(JdbcUtil.suspendSpringTransactional(source));
                TransactionSynchronizationManager.unbindResource(source);
                TransactionSynchronizationManager.bindResource(source, second);
                assertTrue(JdbcUtil.isSpringTransactionalUsed(source));

                assertSame(source, JdbcUtil.suspendSpringTransactional(source));
                try {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
                    TransactionSynchronizationManager.unbindResource(source);
                    TransactionSynchronizationManager.bindResource(source, first);
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
                } finally {
                    JdbcUtil.resumeSpringTransactional(source);
                }
                assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
            } finally {
                JdbcUtil.resumeSpringTransactional(source);
            }
            assertTrue(JdbcUtil.isSpringTransactionalUsed(source));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(source);
        }
    }

    @Test
    void closeHandler_onAnotherThread_leavesTheBoundConnectionToSpring() throws Exception {
        final ConnectionHolder holder = new ConnectionHolder(connection, true);
        holder.requested();
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            final Runnable close = JdbcUtil.createCloseHandler(connection, source);
            try (var executor = Executors.newSingleThreadExecutor()) {
                executor.submit(close).get(10, TimeUnit.SECONDS);
            }
            assertTrue(holder.isOpen());
            assertSame(connection, holder.getConnection());
            verify(connection, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
            holder.released();
        }
    }

    @Test
    void detachAbortedSpringConnection_releasesOnlyTheMatchingSynchronizationHandle() throws SQLException {
        final ConnectionHolder holder = new ConnectionHolder(connection);
        final Connection other = mock(Connection.class);
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            JdbcUtil.detachAbortedSpringConnection(null, source);
            JdbcUtil.detachAbortedSpringConnection(connection, null);
            JdbcUtil.detachAbortedSpringConnection(other, source);
            assertSame(connection, holder.getConnection());
            verifyNoInteractions(other);
            JdbcUtil.detachAbortedSpringConnection(connection, source);
            assertNull(holder.getConnectionHandle());
            assertFalse(JdbcUtil.mayRunInTransaction(source));
            JdbcUtil.detachAbortedSpringConnection(connection, source);
            verify(connection).close();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void detachAbortedSpringConnection_followsTheProxyButDoesNotDetachTheTransactionOwner() throws SQLException {
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(source);
        final ConnectionProxy outer = mock(ConnectionProxy.class);
        when(outer.getTargetConnection()).thenReturn(connection);
        final ConnectionHolder owned = new ConnectionHolder(connection, true);
        TransactionSynchronizationManager.bindResource(source, owned);
        try {
            JdbcUtil.detachAbortedSpringConnection(outer, proxy);
            assertSame(connection, owned.getConnection());
            verify(outer).getTargetConnection();
            verify(outer, never()).close();
            verify(connection, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void isInTransaction_cannotTreatAnAutoCommitReadFailureAsNoTransaction() throws SQLException {
        final SQLException failure = new SQLException("connection lost", "08006");
        when(connection.getAutoCommit()).thenThrow(failure);
        TransactionSynchronizationManager.bindResource(source, new ConnectionHolder(connection, true));
        try {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.isInTransaction(source)).getCause());
            verify(connection, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void isInTransaction_withoutSynchronization_detectsCompletionOfTheActiveSpringTransaction() throws SQLException {
        final boolean previous = TransactionSynchronizationManager.isActualTransactionActive();
        when(connection.getAutoCommit()).thenReturn(false);
        TransactionSynchronizationManager.bindResource(source, new ConnectionHolder(connection, true));
        try {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            assertTrue(JdbcUtil.isInTransaction(source));
            TransactionSynchronizationManager.setActualTransactionActive(true);
            assertFalse(JdbcUtil.isInTransaction(source));
            assertTrue(JdbcUtil.mayRunInTransaction(source));
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
            TransactionSynchronizationManager.setActualTransactionActive(previous);
        }
    }

    @Test
    void markRollbackOnly_distinguishesMissingCompletedAndStillOwnedResources() {
        final IllegalStateException missing = assertThrows(IllegalStateException.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(source));
        assertTrue(missing.getMessage().contains("no connection holder"));

        final IllegalStateException suspended = assertThrows(IllegalStateException.class,
                () -> JdbcUtil.markUnboundSpringTransactionRollbackOnly(source, null));
        assertTrue(suspended.getMessage().contains("suspended"), suspended::getMessage);

        final ConnectionHolder completed = new ConnectionHolder(connection, false);
        assertThrows(IllegalStateException.class, () -> JdbcUtil.markUnboundSpringTransactionRollbackOnly(source, completed));
        assertFalse(completed.isRollbackOnly());

        final ConnectionHolder active = new ConnectionHolder(connection, true);
        assertNull(JdbcUtil.markUnboundSpringTransactionRollbackOnly(null, active));
        assertTrue(active.isRollbackOnly());
    }

    @Test
    void unavailableSpringProxy_fallsBackForOptionalWorkAndPropagatesRollbackFailure() {
        final TransactionAwareDataSourceProxy proxy = mock(TransactionAwareDataSourceProxy.class);
        final NoClassDefFoundError missing = new NoClassDefFoundError("optional Spring class");
        when(proxy.getTargetDataSource()).thenThrow(missing);
        final Runnable action = mock(Runnable.class);
        final ConnectionHolder holder = mock(ConnectionHolder.class);

        assertSame(proxy, JdbcUtil.dataSourceOutsideSpringTransaction(proxy));
        assertFalse(JdbcUtil.isInSpringManagedTransaction(proxy));
        assertNull(JdbcUtil.boundSpringResource(proxy));
        assertNull(JdbcUtil.springResourceRecordingCompletion(proxy));
        assertFalse(JdbcUtil.registerSpringRollbackAction(proxy, action));
        JdbcUtil.releaseUnboundParticipatingConnection(proxy, holder);
        verifyNoInteractions(holder, action);
        JdbcUtil.runAfterCommit(proxy, "key", action);
        verify(action).run();
        assertSame(missing, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markUnboundSpringTransactionRollbackOnly(proxy, holder)));
    }

    @Test
    void missingSpringReleaseMethod_closesTheConnectionDirectly() throws SQLException {
        final Connection second = mock(Connection.class);
        try (MockedStatic<DataSourceUtils> spring = mockStatic(DataSourceUtils.class)) {
            spring.when(() -> DataSourceUtils.releaseConnection(connection, source)).thenThrow(new NoSuchMethodError());
            spring.when(() -> DataSourceUtils.releaseConnection(second, source)).thenThrow(new NoSuchMethodError());
            JdbcUtil.releaseConnection(connection, source);
            JdbcUtil.releaseSpringManagedConnection(second, source);
            verify(connection).close();
            verify(second).close();
        }
    }

    @Test
    void closeHandler_missingSpringIntrospection_stillReleasesTheHandle() {
        try (MockedStatic<DataSourceUtils> spring = mockStatic(DataSourceUtils.class);
             MockedStatic<TransactionSynchronizationManager> synchronization = mockStatic(TransactionSynchronizationManager.class)) {
            spring.when(() -> DataSourceUtils.isConnectionTransactional(connection, source)).thenReturn(true).thenThrow(new NoSuchMethodError());
            synchronization.when(() -> TransactionSynchronizationManager.getResource(source)).thenThrow(new NoClassDefFoundError());
            JdbcUtil.createCloseHandler(connection, source).run();
            JdbcUtil.createCloseHandler(connection, source).run();

            spring.verify(() -> DataSourceUtils.releaseConnection(connection, source), times(2));
        }
    }

    @Test
    void prepareQuery_failedCloseHandlerSetup_keepsTheFailureAndReleasesBothResources() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final IllegalStateException failedProbe = new IllegalStateException("cannot check binding");
        final AssertionError failedClose = new AssertionError("statement close");
        when(connection.prepareStatement("SELECT 1")).thenReturn(statement);
        doThrow(failedClose).when(statement).close();
        try (MockedStatic<DataSourceUtils> spring = mockStatic(DataSourceUtils.class)) {
            spring.when(() -> DataSourceUtils.getConnection(source)).thenReturn(connection);
            spring.when(() -> DataSourceUtils.isConnectionTransactional(connection, source)).thenThrow(failedProbe);

            assertSame(failedProbe, assertThrows(IllegalStateException.class, () -> JdbcUtil.prepareQuery(source, "SELECT 1")));
            assertEquals(List.of(failedClose), List.of(failedProbe.getSuppressed()));
            verify(statement).close();
            spring.verify(() -> DataSourceUtils.releaseConnection(connection, source));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failingConnectionHolder_uncertainOwnershipPreventsParallelWorkUnlessSpringIsMissing(final boolean linkage) {
        final ConnectionHolder holder = mock(ConnectionHolder.class);
        final Throwable failure = linkage ? new NoSuchMethodError() : new IllegalStateException("unavailable");
        when(holder.getConnectionHandle()).thenThrow(failure);
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            assertEquals(!linkage, JdbcUtil.mayRunInTransaction(source));
            assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder));
            assertNull(JdbcUtil.springResourceRecordingCompletion(source));
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void markRollbackOnly_attemptsEveryActiveOwnerAndRetainsProviderFailures() {
        final Map<Object, Object> resources = new LinkedHashMap<>();
        final ConnectionHolder holder = new ConnectionHolder(() -> connection);
        final IllegalStateException first = new IllegalStateException("first provider");
        final IllegalArgumentException second = new IllegalArgumentException("second provider");
        final AssertionError error = new AssertionError("provider error");
        final EntityTransaction one = addProvider(resources, source, true);
        final EntityTransaction two = addProvider(resources, source, true);
        final EntityTransaction three = addProvider(resources, source, true);
        final EntityTransaction success = addProvider(resources, source, true);
        final EntityTransaction inactive = addProvider(resources, source, false);
        final EntityTransaction unrelated = addProvider(resources, mock(DataSource.class), true);
        doThrow(first).when(one).setRollbackOnly();
        doThrow(second).when(two).setRollbackOnly();
        doThrow(error).when(three).setRollbackOnly();

        try (MockedStatic<TransactionSynchronizationManager> spring = mockStatic(TransactionSynchronizationManager.class)) {
            spring.when(() -> TransactionSynchronizationManager.getResource(source)).thenReturn(holder);
            spring.when(TransactionSynchronizationManager::getResourceMap).thenReturn(resources);
            assertSame(error, assertThrows(AssertionError.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(source)));
        }

        assertTrue(holder.isRollbackOnly());
        assertEquals(1, error.getSuppressed().length);
        final var refused = assertInstanceOf(IllegalStateException.class, error.getSuppressed()[0]);
        assertSame(first, refused.getCause());
        assertEquals(List.of(second), List.of(refused.getSuppressed()));
        verify(success).setRollbackOnly();
        verify(inactive, never()).setRollbackOnly();
        verify(unrelated, never()).setRollbackOnly();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void markRollbackOnly_keepsTheFirstProviderErrorUnlessAFatalErrorFollows(final boolean fatal) {
        final Map<Object, Object> resources = new LinkedHashMap<>();
        final ConnectionHolder holder = new ConnectionHolder(() -> connection);
        final Error first = new AssertionError("first provider");
        final Error next = fatal ? new StackOverflowError("second provider") : new AssertionError("second provider");
        final Error last = new AssertionError("third provider");
        final EntityTransaction one = addProvider(resources, source, true);
        final EntityTransaction two = addProvider(resources, source, true);
        final EntityTransaction three = addProvider(resources, source, true);
        final EntityTransaction success = addProvider(resources, source, true);
        doThrow(first).when(one).setRollbackOnly();
        doThrow(next).when(two).setRollbackOnly();
        doThrow(last).when(three).setRollbackOnly();

        try (MockedStatic<TransactionSynchronizationManager> spring = mockStatic(TransactionSynchronizationManager.class)) {
            spring.when(() -> TransactionSynchronizationManager.getResource(source)).thenReturn(holder);
            spring.when(TransactionSynchronizationManager::getResourceMap).thenReturn(resources);
            final Error thrown = assertThrows(Error.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(source));

            assertSame(fatal ? next : first, thrown);
            assertEquals(List.of(fatal ? first : next, last), List.of(thrown.getSuppressed()));
        }
        assertTrue(holder.isRollbackOnly());
        verify(success).setRollbackOnly();
    }

    @Test
    void markRollbackOnly_fallsBackToTheReferencedManagerWithoutAcquiringAConnection() {
        final EntityManager manager = mock(EntityManager.class);
        final EntityTransaction transaction = mock(EntityTransaction.class);
        when(manager.getTransaction()).thenReturn(transaction);
        when(transaction.isActive()).thenReturn(true);
        final EntityManagerFactoryInfo factory = mock(EntityManagerFactoryInfo.class);
        TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(manager));
        try {
            final ConnectionHolder missing = mock(ConnectionHolder.class);
            assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnlyForHolder(source, missing));
            final ConnectionHolder unrelated = new ConnectionHolder(new ManagerHandle(mock(EntityManager.class)));
            assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnlyForHolder(source, unrelated));
            final ConnectionHolder holder = new ConnectionHolder(new ManagerHandle(manager));
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                assertTrue(JdbcUtil.SpringRollbackActions.canMarkRollbackOnlyForHolder(source, holder));
                assertNull(JdbcUtil.markSpringTransactionRollbackOnly(source));
                assertTrue(holder.isRollbackOnly());
                verify(transaction).setRollbackOnly();
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        } finally {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void missingSynchronizationMethods_doNotPreventOptionalCompletionTrackingOrRelease() {
        final ConnectionHolder holder = mock(ConnectionHolder.class);
        doThrow(new NoSuchMethodError()).when(holder).released();
        try (MockedStatic<TransactionSynchronizationManager> synchronization = mockStatic(TransactionSynchronizationManager.class)) {
            synchronization.when(TransactionSynchronizationManager::isSynchronizationActive).thenThrow(new NoSuchMethodError());
            assertNull(JdbcUtil.participationSynchronization());
            JdbcUtil.SpringRollbackActions.watchCompletion(source);
            JdbcUtil.releaseUnboundParticipatingConnection(source, holder);
            verify(holder).released();
        }
    }

    private static EntityTransaction addProvider(final Map<Object, Object> resources, final DataSource owner, final boolean active) {
        final EntityManagerFactoryInfo factory = mock(EntityManagerFactoryInfo.class);
        final EntityManager manager = mock(EntityManager.class);
        final EntityTransaction transaction = mock(ProviderTransaction.class);
        when(factory.getDataSource()).thenReturn(owner);
        when(manager.getTransaction()).thenReturn(transaction);
        when(transaction.isActive()).thenReturn(active);
        resources.put(factory, new EntityManagerHolder(manager));
        return transaction;
    }

    private interface ProviderTransaction extends EntityTransaction {
    }

    // A provider handle can have both a direct manager reference and private superclass state.
    private static final class ManagerHandle extends AtomicReference<Connection> implements ConnectionHandle {
        private static final long serialVersionUID = 1L;
        private final EntityManager manager;
        private int requests;

        ManagerHandle(final EntityManager manager) {
            this.manager = manager;
        }

        @Override
        public Connection getConnection() {
            requests++;
            throw new AssertionError("Unexpected connection request " + requests);
        }
    }
}
