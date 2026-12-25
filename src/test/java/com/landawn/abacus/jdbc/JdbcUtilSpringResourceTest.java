package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHandle;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.Stream;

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
        assertFalse(JdbcUtil.isInTransaction(proxy));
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
            assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(source, missing));
            final ConnectionHolder unrelated = new ConnectionHolder(new ManagerHandle(mock(EntityManager.class)));
            assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(source, unrelated));
            final ConnectionHolder holder = new ConnectionHolder(new ManagerHandle(manager));
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                assertTrue(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(source, holder));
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

    // ---- Spring Proxy Unwrapping, Detachment, ThreadLocal & Rollback Action Internals ----

    interface FakeEntityTransaction {
        void setRollbackOnly();
    }

    static final class UnrelatedEntityTransactionImpl implements FakeEntityTransaction {
        @Override
        public void setRollbackOnly() {
            // no-op
        }
    }

    static class BaseHandle {
        @SuppressWarnings("unused")
        private final Object manager;

        BaseHandle(final Object manager) {
            this.manager = manager;
        }
    }

    static final class SubHandle extends BaseHandle {
        @SuppressWarnings("unused")
        private final int count = 1;

        SubHandle(final Object manager) {
            super(manager);
        }
    }

    @Test
    void detachAbortedSpringConnection_detachesInnerHoldersEvenWhenOuterCloseThrowsError() throws Exception {
        final DataSource innerDs = mock(DataSource.class);
        final TransactionAwareDataSourceProxy outerDs = new TransactionAwareDataSourceProxy(innerDs);
        final Connection innerConn = mock(Connection.class);
        final ConnectionProxy outerConn = mock(ConnectionProxy.class);
        when(outerConn.getTargetConnection()).thenReturn(innerConn);
        final AssertionError outerCloseError = new AssertionError("outer close error");
        doThrow(outerCloseError).when(outerConn).close();

        final class InspectableHolder extends ConnectionHolder {
            InspectableHolder(final Connection conn) {
                super(conn);
                setSynchronizedWithTransaction(true);
            }

            boolean stillHasConnection() {
                return hasConnection();
            }
        }
        final InspectableHolder outerHolder = new InspectableHolder(outerConn);
        final InspectableHolder innerHolder = new InspectableHolder(innerConn);

        TransactionSynchronizationManager.bindResource(outerDs, outerHolder);
        TransactionSynchronizationManager.bindResource(innerDs, innerHolder);
        try {
            final AssertionError thrown = assertThrows(AssertionError.class, () -> JdbcUtil.detachAbortedSpringConnection(outerConn, outerDs, null));
            assertSame(outerCloseError, thrown);
            assertFalse(outerHolder.stillHasConnection(), "outer holder must be detached");
            assertFalse(innerHolder.stillHasConnection(), "inner holder must still be detached when outer close throws");
            verify(outerConn).close();
            verify(innerConn).close();
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(outerDs);
            TransactionSynchronizationManager.unbindResourceIfPossible(innerDs);
        }
    }

    @Test
    void createCloseHandler_tracksIntermediateTransactionAwareProxyBindings() throws Exception {
        final DataSource realDs = mock(DataSource.class);
        final TransactionAwareDataSourceProxy innerProxy = new TransactionAwareDataSourceProxy(realDs);
        final TransactionAwareDataSourceProxy outerProxy = new TransactionAwareDataSourceProxy(innerProxy);
        final Connection conn = mock(Connection.class);

        final ConnectionHolder outerHolder = new ConnectionHolder(conn);
        outerHolder.setSynchronizedWithTransaction(true);
        final ConnectionHolder innerHolder1 = new ConnectionHolder(conn);
        innerHolder1.setSynchronizedWithTransaction(true);
        final ConnectionHolder innerHolder2 = new ConnectionHolder(mock(Connection.class));
        innerHolder2.setSynchronizedWithTransaction(true);
        final ConnectionHolder realHolder = new ConnectionHolder(conn);
        realHolder.setSynchronizedWithTransaction(true);

        TransactionSynchronizationManager.bindResource(outerProxy, outerHolder);
        TransactionSynchronizationManager.bindResource(innerProxy, innerHolder1);
        TransactionSynchronizationManager.bindResource(realDs, realHolder);
        try {
            final Runnable closeHandler = JdbcUtil.createCloseHandler(conn, outerProxy);
            assertNotNull(closeHandler);

            TransactionSynchronizationManager.unbindResource(innerProxy);
            TransactionSynchronizationManager.bindResource(innerProxy, innerHolder2);

            closeHandler.run();
            verify(conn, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(outerProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(innerProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(realDs);
        }
    }

    @Test
    void springConnectionHolderAccessUnwrapsErrorAndRestoresInterrupt() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);

        try {
            // detachSynchronizedConnection -> ConnectionHolder.setConnection(Connection)
            final AssertionError setConnError = new AssertionError("setConnection-error");
            final ConnectionHolder setConnErrorHolder = new ConnectionHolder(conn) {
                @Override
                protected void setConnection(final Connection connection) {
                    throw setConnError;
                }
            };
            TransactionSynchronizationManager.bindResource(ds, setConnErrorHolder);
            assertSame(setConnError, assertThrows(AssertionError.class, () -> JdbcUtil.detachAbortedSpringConnection(conn, ds)));
            TransactionSynchronizationManager.unbindResource(ds);

            final ConnectionHolder setConnInterruptedHolder = new ConnectionHolder(conn) {
                @Override
                protected void setConnection(final Connection connection) {
                    sneakyThrow(new InterruptedException("setConnection-interrupted"));
                }
            };
            TransactionSynchronizationManager.bindResource(ds, setConnInterruptedHolder);
            JdbcUtil.detachAbortedSpringConnection(conn, ds);
            assertTrue(Thread.interrupted(), "interrupt flag must be restored in detachSynchronizedConnection");
            TransactionSynchronizationManager.unbindResource(ds);

            // isTransactionActive -> ConnectionHolder.isTransactionActive()
            final AssertionError activeError = new AssertionError("isTransactionActive-error");
            final ConnectionHolder activeErrorHolder = new ConnectionHolder(conn) {
                @Override
                protected boolean isTransactionActive() {
                    throw activeError;
                }
            };
            TransactionSynchronizationManager.bindResource(ds, activeErrorHolder);
            assertSame(activeError, assertThrows(AssertionError.class, () -> JdbcUtil.isInTransaction(ds)));
            TransactionSynchronizationManager.unbindResource(ds);

            final InterruptedException activeInterrupted = new InterruptedException("isTransactionActive-interrupted");
            final ConnectionHolder activeInterruptedHolder = new ConnectionHolder(conn) {
                @Override
                protected boolean isTransactionActive() {
                    return sneakyThrow(activeInterrupted);
                }
            };
            TransactionSynchronizationManager.bindResource(ds, activeInterruptedHolder);
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.isInTransaction(ds));
            assertSame(activeInterrupted, thrown.getCause());
            assertTrue(Thread.interrupted(), "interrupt flag must be restored in isTransactionActive");
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
            Thread.interrupted();
        }
    }

    @Test
    void createCloseHandler_withTransactionAwareProxyChecksBothDirectAndTargetResources() throws SQLException {
        final JdbcDataSource target = new JdbcDataSource();
        target.setURL("jdbc:h2:mem:close_handler_proxy_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        target.setUser("sa");
        target.setPassword("");
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(target);

        try (Connection keeper = target.getConnection()) {
            // Case 1: synchronization disabled -> target bound, direct resource is null.
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(target);
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate inner = new TransactionTemplate(manager);
            inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            new TransactionTemplate(manager).executeWithoutResult(outerStatus -> {
                final Connection outerConn = ((ConnectionHolder) TransactionSynchronizationManager.getResource(target)).getConnection();
                assertNull(TransactionSynchronizationManager.getResource(proxy));

                final Connection acquired = JdbcUtil.getConnection(proxy);
                final Runnable closeHandler = JdbcUtil.createCloseHandler(acquired, proxy);

                inner.executeWithoutResult(innerStatus -> closeHandler.run());

                try {
                    assertFalse(outerConn.isClosed(), "closing while target holder changed must NOT close outer connection");
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });

            // Case 2: direct resource bound on proxy changes while target resource stays bound.
            final Connection physical = target.getConnection();
            try {
                final ConnectionHolder targetHolder = new ConnectionHolder(physical);
                final ConnectionHolder directHolder = new ConnectionHolder(physical);
                directHolder.requested();
                TransactionSynchronizationManager.bindResource(target, targetHolder);
                TransactionSynchronizationManager.bindResource(proxy, directHolder);

                final Runnable closeHandler = JdbcUtil.createCloseHandler(physical, proxy);

                // Replace ONLY the direct binding on proxy while keeping target binding unchanged.
                TransactionSynchronizationManager.unbindResource(proxy);
                closeHandler.run();

                assertFalse(physical.isClosed(), "closing after direct resource changed must NOT close the connection");
                assertFalse(directHolder.isOpen(), "captured direct holder reference count must be released");
            } finally {
                TransactionSynchronizationManager.unbindResourceIfPossible(proxy);
                TransactionSynchronizationManager.unbindResourceIfPossible(target);
                physical.close();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable, R> R sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }

    @Test
    void mayRunInTransaction_catchesIllegalStateExceptionFromCyclicProxy() {
        final TransactionAwareDataSourceProxy proxyA = new TransactionAwareDataSourceProxy();
        final TransactionAwareDataSourceProxy proxyB = new TransactionAwareDataSourceProxy(proxyA);
        proxyA.setTargetDataSource(proxyB);

        final DataSource otherDs = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class));
        holder.setSynchronizedWithTransaction(true);
        TransactionSynchronizationManager.bindResource(otherDs, holder);
        try {
            assertTrue(JdbcUtil.callOutsideTransaction(otherDs, () -> JdbcUtil.mayRunInTransaction(proxyA)));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(otherDs);
        }
    }

    @Test
    void watchCompletion_handlesSyncClearedDuringProxyUnwrap() {
        final DataSource realDs = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class));
        holder.setSynchronizedWithTransaction(true);
        final DataSource clearingProxy = mock(DataSource.class, org.mockito.Mockito.withSettings().extraInterfaces(InfrastructureProxy.class));
        when(((InfrastructureProxy) clearingProxy).getWrappedObject()).thenAnswer(inv -> {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            return realDs;
        });

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.bindResource(realDs, holder);
        try {
            assertDoesNotThrow(() -> JdbcUtil.SpringRollbackActions.watchCompletion(clearingProxy));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(realDs);
        }
    }

    @Test
    void entityTransactionTypeAndRefersToCacheFields() throws Exception {
        final Class<?> actionsClass = Class.forName("com.landawn.abacus.jdbc.JdbcUtil$SpringRollbackActions");

        final Method entityTxType = actionsClass.getDeclaredMethod("entityTransactionType", Class.class);
        entityTxType.setAccessible(true);
        assertThrows(NoSuchMethodException.class, () -> {
            try {
                entityTxType.invoke(null, UnrelatedEntityTransactionImpl.class);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        });

        final Method refersTo = actionsClass.getDeclaredMethod("refersTo", Object.class, Object.class);
        refersTo.setAccessible(true);
        final Object em = new Object();
        final SubHandle handle = new SubHandle(em);
        assertTrue((boolean) refersTo.invoke(null, handle, em));
        assertTrue((boolean) refersTo.invoke(null, handle, em));
        assertFalse((boolean) refersTo.invoke(null, handle, new Object()));
    }

    @Test
    void springDisabledThreadLocalHoldsNoValueAfterRead() throws Exception {
        final AtomicReference<Boolean> rawTlAfterRead = new AtomicReference<>(Boolean.TRUE);
        final Thread worker = new Thread(() -> {
            JdbcUtil.isSpringTransactionalUsed(source);
            rawTlAfterRead.set(JdbcUtil.isSpringTransactionalDisabled_TL.get());
        });
        worker.start();
        worker.join();
        assertNull(rawTlAfterRead.get(), "Reading isSpringTransactionalUsed must leave the ThreadLocal without a value");
    }

    // ---- Spring Failure Precedence & Interrupt Preservation ----

    private static Error springVmError(final String kind) {
        return "oom".equals(kind) ? new OutOfMemoryError("cleanup") : new StackOverflowError("cleanup");
    }

    private static DataSource proxyFailingWith(final RuntimeException failure) {
        return new TransactionAwareDataSourceProxy() {
            @Override
            public DataSource getTargetDataSource() {
                throw failure;
            }
        };
    }

    private static DataSource proxyFailingWith(final Error failure) {
        return new TransactionAwareDataSourceProxy() {
            @Override
            public DataSource getTargetDataSource() {
                throw failure;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "oom", "soe" })
    void beginTransaction_vmErrorReleasingTheSpringBindingWinsOverTheBeginFailure(final String kind) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final SQLException readFailure = new SQLException("getAutoCommit");
        when(conn.getAutoCommit()).thenThrow(readFailure);
        final Error fatal = springVmError(kind);
        final ConnectionHolder holder = new ConnectionHolder(conn) {
            @Override
            public void released() {
                throw fatal;
            }
        };

        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            assertSame(fatal, assertThrows(fatal.getClass(), () -> JdbcUtil.beginTransaction(ds)));

            assertEquals(1, fatal.getSuppressed().length);
            final UncheckedSQLException beginFailure = assertInstanceOf(UncheckedSQLException.class, fatal.getSuppressed()[0]);
            assertSame(readFailure, beginFailure.getCause());
            assertSame(holder, TransactionSynchronizationManager.getResource(ds));
            assertNull(TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL));
        } finally {
            TransactionSynchronizationManager.unbindResource(ds);
        }
    }

    @ParameterizedTest
    @CsvSource({ "bound,oom", "bound,soe", "unbound,oom", "unbound,soe" })
    void markRollbackOnly_vmErrorOfTheLoggerWinsOverTheLinkageError(final String method, final String kind) {
        final NoClassDefFoundError linkage = new NoClassDefFoundError("org/springframework/Missing");
        final DataSource ds = proxyFailingWith(linkage);
        final Error fatal = springVmError(kind);

        try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
            util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(fatal);

            assertSame(fatal, assertThrows(fatal.getClass(), () -> {
                if ("bound".equals(method)) {
                    JdbcUtil.markSpringTransactionRollbackOnly(ds);
                } else {
                    JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, new ConnectionHolder(mock(Connection.class), true));
                }
            }));
        }

        assertEquals(List.of(linkage), List.of(fatal.getSuppressed()));
    }

    @Test
    void markRollbackOnly_ordinaryLinkageErrorIsThrownWhenTheLoggerSucceeds() {
        final NoClassDefFoundError linkage = new NoClassDefFoundError("org/springframework/Missing");
        final DataSource ds = proxyFailingWith(linkage);

        assertSame(linkage, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(ds)));
        assertSame(linkage,
                assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, mock(ConnectionHolder.class))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "springResourceRecordingCompletion", "hasSpringTransactionCompleted", "watchCompletion" })
    void interruptedSpringLookupRestoresTheInterruptFlag(final String lookup) {
        final UncheckedInterruptedException interrupt = new UncheckedInterruptedException(new InterruptedException("lookup"));
        final DataSource ds = proxyFailingWith(interrupt);
        final boolean synchronizing = "watchCompletion".equals(lookup);

        if (synchronizing) {
            TransactionSynchronizationManager.initSynchronization();
        }
        try {
            assertFalse(Thread.currentThread().isInterrupted());

            switch (lookup) {
                case "springResourceRecordingCompletion" -> assertNull(JdbcUtil.springResourceRecordingCompletion(ds));
                case "hasSpringTransactionCompleted" -> {
                    final ConnectionHolder holder = mock(ConnectionHolder.class);
                    when(holder.getConnectionHandle()).thenThrow(interrupt);
                    assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder));
                }
                default -> JdbcUtil.SpringRollbackActions.watchCompletion(ds);
            }

            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            if (synchronizing) {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }

    // ---- Spring Suspension & Toggle Logger Failures ----

    private static final String SUSPENSION_MESSAGE = "Spring Transactional integration for a data source";

    @Test
    void suspensionLoggerFailureDoesNotPreventOrDuplicateSuspension() {
        assertTrue(JdbcUtil.isInSpring);
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertSame(ds, JdbcUtil.suspendSpringTransactional(ds));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                assertNull(JdbcUtil.suspendSpringTransactional(ds));
            });

            assertEquals(1, failures.get());
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
    }

    @Test
    void outsideTransactionCallersRunTheCommandAndRestoreParticipationWhenLoggingFails() {
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertEquals(1, JdbcUtil.callOutsideTransaction(ds, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                    return runs.incrementAndGet();
                }));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));

                final IllegalArgumentException commandFailure = new IllegalArgumentException("command");
                assertSame(commandFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                    runs.incrementAndGet();
                    throw commandFailure;
                })));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            });
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertEquals(2, runs.get());
        assertEquals(2, failures.get());
    }

    @Test
    void enclosingSuspensionIsKeptUntilItsOwnCallEnds() {
        final DataSource ds = mock(DataSource.class);
        final DataSource other = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        final Integer result = JdbcUtil.callOutsideTransaction(ds, () -> {
            assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));

            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                JdbcUtil.runOutsideTransaction(ds, () -> assertFalse(JdbcUtil.isSpringTransactionalUsed(ds)));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));

                JdbcUtil.runOutsideTransaction(other, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(other));
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                });
                assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
            });

            return 7;
        });

        assertEquals(7, result);
        assertEquals(1, failures.get());
        assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
    }

    @Test
    void suspensionEndsAfterTheCommand() {
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("never logged", failures, () -> {
            assertEquals(7, JdbcUtil.callOutsideTransaction(ds, () -> {
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                return 7;
            }));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));

            final IllegalArgumentException commandFailure = new IllegalArgumentException("command");
            assertSame(commandFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                throw commandFailure;
            })));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
        });

        assertEquals(0, failures.get());
    }

    @Nested
    class SpringToggleLoggerFailure {

        @AfterEach
        void resetThreadLocal() {
            JdbcUtil.isSpringTransactionalDisabled_TL.remove();
        }

        @Test
        void loggerFailingWhileReEnablingLeavesSpringParticipationEnabled() {
            assertTrue(JdbcUtil.isInSpring);
            final AtomicInteger failures = new AtomicInteger();
            final AtomicInteger runs = new AtomicInteger();

            withLoggerFailingOn("Re-enabled Spring", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                    assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                    runs.incrementAndGet();
                }));
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

                assertThrows(RuntimeException.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                    assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                    return runs.incrementAndGet();
                }));
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
            });

            assertEquals(2, runs.get());
            assertEquals(2, failures.get());
        }

        @Test
        void loggerFailingWhileReEnablingKeepsTheActionsFailurePrimary() {
            assertTrue(JdbcUtil.isInSpring);
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("Re-enabled Spring Transactional integration", failures, () -> {
                final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
                assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                    assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                    throw actionFailure;
                })));
                JdbcUtilLoggingTest.assertLoggerFailure(actionFailure.getSuppressed());
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

                final java.io.IOException callableFailure = new java.io.IOException("callable");
                assertSame(callableFailure, assertThrows(java.io.IOException.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                    assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                    throw callableFailure;
                })));
                JdbcUtilLoggingTest.assertLoggerFailure(callableFailure.getSuppressed());
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
            });

            assertEquals(2, failures.get());
        }

        @Test
        void virtualMachineErrorWhileReEnablingPropagatesWithTheActionsFailureSuppressed() {
            assertTrue(JdbcUtil.isInSpring);
            final StackOverflowError restoreError = new StackOverflowError("re-enable overflow");
            final InterruptedException actionFailure = new InterruptedException("action interrupted");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.doNotUseSpringTransactional(false)).thenThrow(restoreError);

                assertSame(restoreError, assertThrows(StackOverflowError.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                    throw actionFailure;
                })));
                assertTrue(Thread.interrupted(), "the suppressed InterruptedException of the action must re-set the interrupt flag");
                assertEquals(1, restoreError.getSuppressed().length);
                assertSame(actionFailure, restoreError.getSuppressed()[0]);
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void loggerFailingWhileDisablingLeavesSpringParticipationEnabled() {
            final AtomicInteger failures = new AtomicInteger();
            final AtomicInteger runs = new AtomicInteger();

            withLoggerFailingOn("Disabled Spring", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.runIgnoringSpringTransaction(runs::incrementAndGet));
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());

                assertThrows(RuntimeException.class, () -> JdbcUtil.callIgnoringSpringTransaction(runs::incrementAndGet));
                assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
            });

            assertEquals(0, runs.get());
            assertEquals(2, failures.get());
        }

        @Test
        void toggleIsRestoredAfterTheAction() {
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("never logged", failures, () -> {
                final Integer result = JdbcUtil.callIgnoringSpringTransaction(() -> {
                    JdbcUtil.runIgnoringSpringTransaction(() -> assertTrue(JdbcUtil.isSpringTransactionalNotUsed()));
                    assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                    return 7;
                });

                assertEquals(7, result);
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

                final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
                assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                    throw actionFailure;
                })));
                assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
            });

            assertEquals(0, failures.get());
        }
    }

    // ---- Spring Close Handler H2 Integration Tests ----

    @Nested
    @Tag("integration")
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class SpringCloseHandlerIntegration {

        private final JdbcDataSource dataSource = new JdbcDataSource();
        private Connection keeper;

        @BeforeAll
        void createDatabase() throws SQLException {
            dataSource.setURL("jdbc:h2:mem:spring_close_handler_" + UUID.randomUUID());
            keeper = dataSource.getConnection();

            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE close_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(10))");
            }
        }

        @BeforeEach
        void resetRows() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.executeUpdate("DELETE FROM close_item");
            }
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @Test
        void queryClosedInsideIgnoringScope_leavesSpringsConnectionToTheTransaction() {
            transactionTemplate().executeWithoutResult(status -> {
                final Connection spring = DataSourceUtils.getConnection(dataSource);

                try {
                    insert(spring, "before");
                    final PreparedQuery query = JdbcUtil.prepareQuery(dataSource, "SELECT COUNT(*) FROM close_item");

                    JdbcUtil.runIgnoringSpringTransaction(() -> assertEquals(1, query.queryForInt().orElseThrow()));

                    assertFalse(spring.isClosed());
                    assertTrue(DataSourceUtils.isConnectionTransactional(spring, dataSource));
                    insert(spring, "after");
                } catch (final SQLException e) {
                    throw new IllegalStateException(e);
                } finally {
                    DataSourceUtils.releaseConnection(spring, dataSource);
                }
            });

            assertEquals(2, countItems());
        }

        @Test
        void explicitCloseAndLazyStreamInsideIgnoringScope_leaveSpringsConnectionToTheTransaction() {
            transactionTemplate().executeWithoutResult(status -> {
                final Connection spring = DataSourceUtils.getConnection(dataSource);

                try {
                    insert(spring, "before");
                    final PreparedQuery query = JdbcUtil.prepareQuery(dataSource, "SELECT COUNT(*) FROM close_item").closeAfterExecution(false);
                    assertEquals(1, query.queryForInt().orElseThrow());

                    JdbcUtil.runIgnoringSpringTransaction(query::close);

                    assertFalse(spring.isClosed());

                    final Stream<Long> ids = JdbcUtil.prepareQuery(dataSource, "SELECT id FROM close_item").stream(Long.class);

                    JdbcUtil.runIgnoringSpringTransaction(() -> {
                        try (ids) {
                            assertEquals(1, ids.count());
                        }
                    });

                    assertFalse(spring.isClosed());
                    insert(spring, "after");
                } catch (final SQLException e) {
                    throw new IllegalStateException(e);
                } finally {
                    DataSourceUtils.releaseConnection(spring, dataSource);
                }
            });

            assertEquals(2, countItems());
        }

        @ParameterizedTest(name = "requiresNew={0}, proxy={1}, tracked={2}")
        @CsvSource({ "true,false,false", "false,false,false", "true,true,false", "false,true,false", "true,false,true", "false,false,true", "true,true,true",
                "false,true,true" })
        void closingWhileTheOriginalHolderIsSuspendedPreservesItsConnection(final boolean requiresNew, final boolean proxy, final boolean tracked)
                throws SQLException {
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
            if (tracked) {
                SpringTransactionTracker.register(manager);
            }
            final TransactionTemplate inner = new TransactionTemplate(manager);
            inner.setPropagationBehavior(requiresNew ? TransactionDefinition.PROPAGATION_REQUIRES_NEW : TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            final DataSource querySource = proxy ? new TransactionAwareDataSourceProxy(dataSource) : dataSource;
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final Connection original = ((ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource)).getConnection();
                try (PreparedQuery query = JdbcUtil.prepareQuery(querySource, "SELECT 1")) {
                    inner.executeWithoutResult(innerStatus -> query.close());
                    assertFalse(original.isClosed(), "closing the query must not close a suspended transaction's connection");
                    assertEquals(1, JdbcUtil.executeUpdate(dataSource, "INSERT INTO close_item(name) VALUES ('outer')"));
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });
            try (Statement statement = keeper.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM close_item")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
        }

        @ParameterizedTest(name = "requiresNew={0}, proxies={1}")
        @CsvSource({ "true,1", "false,1", "true,2", "false,2" })
        void closingThroughAProxyWithoutSynchronizationPreservesTheSuspendedConnection(final boolean requiresNew, final int proxies) throws SQLException {
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate inner = new TransactionTemplate(manager);
            inner.setPropagationBehavior(requiresNew ? TransactionDefinition.PROPAGATION_REQUIRES_NEW : TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(dataSource);
            final DataSource querySource = proxies == 1 ? proxy : new TransactionAwareDataSourceProxy(proxy);

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final Connection original = ((ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource)).getConnection();
                try (PreparedQuery query = JdbcUtil.prepareQuery(querySource, "SELECT 1")) {
                    inner.executeWithoutResult(innerStatus -> query.close());
                    assertFalse(original.isClosed(), "closing the query must not close a suspended transaction's connection");
                    insert(original, "outer");
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });

            assertEquals(1, countItems());
        }

        @Test
        void queryOutsideSpringTransaction_closesItsOwnConnection() throws SQLException {
            final PreparedQuery query = JdbcUtil.prepareQuery(dataSource, "SELECT COUNT(*) FROM close_item").closeAfterExecution(false);
            final Connection own = query.stmt.getConnection();

            assertEquals(0, query.queryForInt().orElseThrow());
            JdbcUtil.runIgnoringSpringTransaction(query::close);

            assertTrue(own.isClosed());
        }

        private TransactionTemplate transactionTemplate() {
            return new TransactionTemplate(SpringTestTransactions.manager(dataSource));
        }

        private static void insert(final Connection connection, final String name) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO close_item (name) VALUES ('" + name + "')");
            }
        }

        private int countItems() {
            try (Statement statement = keeper.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM close_item")) {
                assertTrue(resultSet.next());
                return resultSet.getInt(1);
            } catch (final SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
