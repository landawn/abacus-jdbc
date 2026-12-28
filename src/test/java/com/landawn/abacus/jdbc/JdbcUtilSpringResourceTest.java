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
import static org.mockito.Mockito.doAnswer;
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
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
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

    // A lost connection fails the commit, and Spring still runs the completion callbacks with its holder bound. Work there is
    // outside the completing transaction, so its state must not be read from the lost connection.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void isInTransaction_afterAFailedCommit_doesNotReadTheLostConnection(final boolean tracked) throws SQLException {
        final SQLException lost = new SQLException("connection lost", "08006");
        final Connection independent = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection, independent);
        when(connection.getAutoCommit()).thenReturn(true);
        doAnswer(invocation -> {
            when(connection.getAutoCommit()).thenThrow(lost);
            throw lost;
        }).when(connection).commit();
        final DataSourceTransactionManager manager = tracked ? SpringTestTransactions.manager(source) : new DataSourceTransactionManager(source);
        final AtomicInteger status = new AtomicInteger(-1);
        final AtomicReference<Boolean> inTransaction = new AtomicReference<>();
        final AtomicReference<Throwable> callbackFailure = new AtomicReference<>();

        assertThrows(TransactionException.class, () -> new TransactionTemplate(manager).executeWithoutResult(ignored -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(final int completionStatus) {
                    status.set(completionStatus);
                    try {
                        inTransaction.set(JdbcUtil.isInTransaction(source));
                        if (tracked) {
                            try (SqlTransaction audit = JdbcUtil.beginTransaction(source)) {
                                audit.commit();
                            }
                        }
                    } catch (final Throwable e) { // Spring only logs a failing callback
                        callbackFailure.set(e);
                    }
                }
            });
        }));

        assertNull(callbackFailure.get());
        assertEquals(TransactionSynchronization.STATUS_UNKNOWN, status.get());
        assertEquals(false, inTransaction.get());
        verify(independent, times(tracked ? 1 : 0)).commit();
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
            manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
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
            manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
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

    // ---- Additional Spring Resource, Binding, RollbackActions & Suspension Branch Coverage ----

    interface InfrastructureDataSource extends DataSource, InfrastructureProxy {
    }

    private static ConnectionHolder activeConnectionHolder(final Connection conn) {
        return new ConnectionHolder(conn) {
            {
                setTransactionActive(true);
            }
        };
    }

    private static ConnectionHolder activeConnectionHolder(final ConnectionHandle handle) {
        return new ConnectionHolder(handle) {
            {
                setTransactionActive(true);
            }
        };
    }

    @Test
    void releaseConnectionAndUnboundParticipatingConnection_coverNullAndProxyBranches() throws SQLException {
        final Connection conn1 = mock(Connection.class);
        JdbcUtil.releaseConnection(conn1, null);
        verify(conn1).close();

        final Connection conn2 = mock(Connection.class);
        final DataSource ds = mock(DataSource.class);
        JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.releaseConnection(conn2, ds));
        verify(conn2).close();

        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class));
        holder.requested();
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(ds);
        // Proxied DataSource: unwrapSpringDataSource(proxy) != proxy -> does not release holder directly.
        JdbcUtil.releaseUnboundParticipatingConnection(proxy, holder);
        assertTrue(holder.isOpen());
        // Plain DataSource: unwrapSpringDataSource(ds) == ds -> releases holder request.
        JdbcUtil.releaseUnboundParticipatingConnection(ds, holder);
        assertFalse(holder.isOpen());
    }

    @Test
    void detachAbortedSpringConnection_handlesSelfProxyCycleProxyAndNonConnectionProxy() {
        // 1. Self-referencing proxy (target == source).
        final TransactionAwareDataSourceProxy selfProxy = new TransactionAwareDataSourceProxy();
        selfProxy.setTargetDataSource(selfProxy);
        JdbcUtil.detachAbortedSpringConnection(mock(ConnectionProxy.class), selfProxy);

        // 2. Cyclic proxy chain with ConnectionProxy (visited.put(source, TRUE) != null stops loop).
        final TransactionAwareDataSourceProxy proxyA = mock(TransactionAwareDataSourceProxy.class);
        final TransactionAwareDataSourceProxy proxyB = new TransactionAwareDataSourceProxy(proxyA);
        when(proxyA.getTargetDataSource()).thenReturn(proxyB);
        final ConnectionProxy connProxyA = mock(ConnectionProxy.class);
        final ConnectionProxy connProxyB = mock(ConnectionProxy.class);
        when(connProxyA.getTargetConnection()).thenReturn(connProxyB);
        when(connProxyB.getTargetConnection()).thenReturn(connProxyA);
        JdbcUtil.detachAbortedSpringConnection(connProxyA, proxyA);

        // 3. Non-ConnectionProxy connection through a proxy (targetConn == null -> loop exits on current == null).
        final DataSource targetDs = mock(DataSource.class);
        final TransactionAwareDataSourceProxy plainProxy = new TransactionAwareDataSourceProxy(targetDs);
        JdbcUtil.detachAbortedSpringConnection(mock(Connection.class), plainProxy);
    }

    @Test
    void createCloseHandler_coversNullArgsDiagnosticFailureAndTargetResourceEdgeCases() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        JdbcUtil.createCloseHandler(null, ds).run();
        JdbcUtil.createCloseHandler(conn, null).run();
        verify(conn).close();

        // getSpringTargetResources: self-referencing proxy (target == ds), cycle (resources.containsKey), and LinkageError.
        final Connection springConn = mock(Connection.class);
        final TransactionAwareDataSourceProxy selfProxy = new TransactionAwareDataSourceProxy();
        selfProxy.setTargetDataSource(selfProxy);
        try (MockedStatic<DataSourceUtils> utils = mockStatic(DataSourceUtils.class)) {
            utils.when(() -> DataSourceUtils.isConnectionTransactional(springConn, selfProxy)).thenReturn(true);
            assertNotNull(JdbcUtil.createCloseHandler(springConn, selfProxy));

            final TransactionAwareDataSourceProxy cycleB = mock(TransactionAwareDataSourceProxy.class);
            final TransactionAwareDataSourceProxy cycleA = new TransactionAwareDataSourceProxy(cycleB);
            when(cycleB.getTargetDataSource()).thenReturn(cycleB);
            utils.when(() -> DataSourceUtils.isConnectionTransactional(springConn, cycleA)).thenReturn(true);
            assertNotNull(JdbcUtil.createCloseHandler(springConn, cycleA));

            final TransactionAwareDataSourceProxy linkageProxy = mock(TransactionAwareDataSourceProxy.class);
            when(linkageProxy.getTargetDataSource()).thenThrow(new LinkageError("partial spring"));
            utils.when(() -> DataSourceUtils.isConnectionTransactional(springConn, linkageProxy)).thenReturn(true);
            assertNotNull(JdbcUtil.createCloseHandler(springConn, linkageProxy));

            // Diagnostic error from releaseSpringManagedConnection when DataSourceUtils throws LinkageError,
            // conn.close() throws SQLException, and logger fails with AssertionError.
            final Connection failingConn = mock(Connection.class);
            doThrow(new SQLException("close failed")).when(failingConn).close();
            utils.when(() -> DataSourceUtils.isConnectionTransactional(failingConn, ds)).thenReturn(true);
            utils.when(() -> DataSourceUtils.releaseConnection(failingConn, ds)).thenThrow(new LinkageError("release link"));
            final Runnable closeHandler = JdbcUtil.createCloseHandler(failingConn, ds);
            final AssertionError logFailure = new AssertionError("appender failed");
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close Connection", new AtomicInteger(), () -> logFailure,
                    () -> assertSame(logFailure, assertThrows(AssertionError.class, closeHandler::run)));
        }
    }

    @Test
    void springAutoCommitEnabledCompletingAndInfrastructureProxyUnwrap() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection boundConn = mock(Connection.class);
        when(boundConn.getAutoCommit()).thenReturn(true);
        final Connection ownConn = mock(Connection.class);
        when(ownConn.getAutoCommit()).thenReturn(true);
        when(ds.getConnection()).thenReturn(ownConn);

        final ConnectionHolder activeHolder = activeConnectionHolder(boundConn);
        final var trackedOwner = SpringTransactionOwners.began(new Object(), activeHolder, () -> false, "auto-commit-on");
        final DataSource untrackedDs = mock(DataSource.class);
        final Connection untrackedConn = mock(Connection.class);
        when(untrackedConn.getAutoCommit()).thenReturn(false);
        final ConnectionHolder untrackedHolder = activeConnectionHolder(untrackedConn);

        TransactionSynchronizationManager.bindResource(ds, activeHolder);
        TransactionSynchronizationManager.bindResource(untrackedDs, untrackedHolder);
        TransactionSynchronizationManager.initSynchronization();
        try {
            // Auto-commit enabled on bound holder => not participating; begins local transaction on own connection.
            assertFalse(JdbcUtil.isInTransaction(ds));
            try (SqlTransaction tx = JdbcUtil.beginTransaction(ds)) {
                assertTrue(JdbcUtil.isInTransaction(ds));
                tx.rollback();
            }

            // isSpringTransactionCompleting (via untracked holder) when synchronization is active with no SpringRollbackActions,
            // then with non-completing SpringRollbackActions, then completing.
            assertTrue(JdbcUtil.isInTransaction(untrackedDs));
            final var actions = JdbcUtil.SpringRollbackActions.registerFirst(null);
            assertNotNull(actions);
            assertTrue(JdbcUtil.isInTransaction(untrackedDs));
            actions.afterCommit();
            assertFalse(JdbcUtil.isInTransaction(untrackedDs));
        } finally {
            trackedOwner.completed();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
            TransactionSynchronizationManager.unbindResourceIfPossible(untrackedDs);
        }

        // unwrapSpringDataSource with TransactionAwareDataSourceProxy wrapping an InfrastructureProxy.
        final DataSource leaf = mock(DataSource.class);
        final InfrastructureDataSource alias = mock(InfrastructureDataSource.class);
        when(alias.getWrappedObject()).thenReturn(leaf);
        final TransactionAwareDataSourceProxy outer = new TransactionAwareDataSourceProxy(alias);
        assertSame(alias, JdbcUtil.dataSourceOutsideSpringTransaction(outer));
    }

    @Test
    void springRollbackActions_registerFirstOrderWatchMultipleHoldersAndCompletionChecks() {
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final ConnectionHolder holder1 = activeConnectionHolder(mock(Connection.class));
        final ConnectionHolder holder2 = new ConnectionHolder(mock(Connection.class));

        final ConnectionHandle customHandle = mock(ConnectionHandle.class);
        final ConnectionHolder ormHolder = activeConnectionHolder(customHandle);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.bindResource(ds1, holder1);
        TransactionSynchronizationManager.bindResource(ds2, holder2);
        try {
            // Pre-install another synchronization BEFORE SpringRollbackActions so registerFirst must reorder and skip actions.
            final TransactionSynchronization otherSync = new TransactionSynchronization() {
            };
            TransactionSynchronizationManager.registerSynchronization(otherSync);
            assertTrue(JdbcUtil.registerSpringRollbackAction(ds1, () -> {
            }));
            final var first = JdbcUtil.SpringRollbackActions.registerFirst(null);
            assertSame(first, TransactionSynchronizationManager.getSynchronizations().getFirst());
            assertEquals(2, TransactionSynchronizationManager.getSynchronizations().size());

            // watchCompletion on ds1 then ds2 exercises watching != null && !watchedHolders.contains(holder2).
            JdbcUtil.SpringRollbackActions.watchCompletion(ds1);
            JdbcUtil.SpringRollbackActions.watchCompletion(ds2);
            JdbcUtil.SpringRollbackActions.watchCompletion(ds2);

            // springResourceRecordingCompletion and hasSpringTransactionCompleted branches.
            assertSame(holder1, JdbcUtil.springResourceRecordingCompletion(ds1));
            assertNull(JdbcUtil.springResourceRecordingCompletion(ds2)); // not transaction-active
            assertNull(JdbcUtil.springResourceRecordingCompletion(mock(DataSource.class))); // unbound

            assertFalse(JdbcUtil.hasSpringTransactionCompleted("not-a-holder"));
            assertFalse(JdbcUtil.hasSpringTransactionCompleted(ormHolder));
            assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder1));
            assertTrue(JdbcUtil.hasSpringTransactionCompleted(holder2));

            // canMarkRollbackOnly with non-ConnectionHolder returns true.
            assertTrue(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(ds1, "not-a-holder"));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(ds1);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds2);
        }
    }

    @Test
    void springRollbackActions_markUnboundNullKeyAndTrackedUnsynchronizedOwner() {
        final DataSource ds = mock(DataSource.class);
        final ConnectionHolder activeHolder = activeConnectionHolder(mock(Connection.class));

        // dataSourceKey == null skips rollback action execution after marking holder rollback-only.
        assertNull(JdbcUtil.markUnboundSpringTransactionRollbackOnly(null, activeHolder));
        assertTrue(activeHolder.isRollbackOnly());

        // Untracked active holder (owner == null) with non-null dataSourceKey.
        final ConnectionHolder untracked = activeConnectionHolder(mock(Connection.class));
        assertNull(JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, untracked));
        assertTrue(untracked.isRollbackOnly());

        // Tracked owner without synchronization (owner != null && owner.synchronization() == null).
        final ConnectionHolder trackedNoSync = activeConnectionHolder(mock(Connection.class));
        final Object txObj = new Object();
        SpringTransactionOwners.began(txObj, trackedNoSync, () -> false, "no-sync-tx");
        assertNull(JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, trackedNoSync));
        assertTrue(trackedNoSync.isRollbackOnly());
        SpringTransactionOwners.of(trackedNoSync).completed();
    }

    public static final class FakeNonJpaEntityTransaction {
        public boolean isActive() {
            return true;
        }
    }

    public static final class FakeNonJpaEntityManager {
        private final FakeNonJpaEntityTransaction tx = new FakeNonJpaEntityTransaction();

        public FakeNonJpaEntityTransaction getTransaction() {
            return tx;
        }
    }

    public static final class FakeNonJpaEntityManagerHolder extends EntityManagerHolder {
        private final FakeNonJpaEntityManager customEm;

        FakeNonJpaEntityManagerHolder(final FakeNonJpaEntityManager customEm) {
            super(mock(EntityManager.class));
            this.customEm = customEm;
        }

        public FakeNonJpaEntityManager getCustom() {
            return customEm;
        }
    }

    public static final class JavaxEntityManagerHolder extends EntityManagerHolder {
        private final javax.persistence.EntityManager javaxEm;

        JavaxEntityManagerHolder(final javax.persistence.EntityManager javaxEm) {
            super(mock(EntityManager.class));
            this.javaxEm = javaxEm;
        }

        public javax.persistence.EntityManager getJavaxEm() {
            return javaxEm;
        }
    }

    @Test
    void springRollbackActions_jpaJavaxEntityTransactionAndNonEntityTransactionFailure() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final ConnectionHandle ormHandle = mock(ConnectionHandle.class);
        final ConnectionHolder ormHolder = activeConnectionHolder(ormHandle);

        // 1. javax.persistence.EntityTransaction recognized by entityTransactionType (L16937).
        final javax.persistence.EntityTransaction javaxTx = mock(javax.persistence.EntityTransaction.class);
        when(javaxTx.isActive()).thenReturn(true);
        final Method entityTxType = JdbcUtil.SpringRollbackActions.class.getDeclaredMethod("entityTransactionType", Class.class);
        entityTxType.setAccessible(true);
        assertSame(javax.persistence.EntityTransaction.class, entityTxType.invoke(null, javaxTx.getClass()));

        // 2. markJpaTransactionsRollbackOnly catching NoSuchMethodException (not InvocationTargetException, L16773).
        final EntityManagerFactoryInfo emfInfo = mock(EntityManagerFactoryInfo.class);
        when(emfInfo.getDataSource()).thenReturn(ds);
        final EntityManager badEm = mock(EntityManager.class);
        // Custom EntityTransaction subclass without jakarta/javax EntityTransaction interface cannot happen via EntityManager,
        // so invoke markJpaTransactionsRollbackOnly via a holder whose getTransaction() returns a proxy with a failing Method.invoke
        // or test directly with an EntityManagerHolder whose getEntityManager() returns FakeNonJpaEntityManager?
        // EntityManagerHolder.getEntityManager() is final returning jakarta.persistence.EntityManager; instead mock EntityManager
        // returning null EntityTransaction? No, isActive() would fail first in jpaOwnerTransactions.
        // We can invoke markRollbackOnly with an EntityTransaction whose setRollbackOnly throws RuntimeException directly or
        // test entityTransactionType throwing NoSuchMethodException for a non-EntityTransaction class!
        final InvocationTargetException noIface = assertThrows(InvocationTargetException.class,
                () -> entityTxType.invoke(null, FakeNonJpaEntityTransaction.class));
        assertInstanceOf(NoSuchMethodException.class, noIface.getCause());

        // Also exercise javax.persistence.EntityTransaction through SET_ROLLBACK_ONLY_BY_TRANSACTION_CLASS.
        final var field = JdbcUtil.SpringRollbackActions.class.getDeclaredField("SET_ROLLBACK_ONLY_BY_TRANSACTION_CLASS");
        field.setAccessible(true);
        final JdbcUtil.MethodValue mv = (JdbcUtil.MethodValue) field.get(null);
        mv.methodOf(javaxTx.getClass()).invoke(javaxTx);
        verify(javaxTx).setRollbackOnly();

        // Exercise markRollbackOnly with a jakarta EntityTransaction throwing RuntimeException inside setRollbackOnly.
        final EntityTransaction jakartaTx = mock(EntityTransaction.class);
        when(jakartaTx.isActive()).thenReturn(true);
        doThrow(new IllegalStateException("refused")).when(jakartaTx).setRollbackOnly();
        when(badEm.getTransaction()).thenReturn(jakartaTx);
        final EntityManagerHolder emHolder = new EntityManagerHolder(badEm);

        TransactionSynchronizationManager.bindResource(ds, ormHolder);
        TransactionSynchronizationManager.bindResource(emfInfo, emHolder);
        try {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(ds));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(emfInfo);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
        }
    }

    @Test
    void springRollbackActions_nestedScopesSavepointRollbackAndAfterCompletionBranches() {
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final ConnectionHolder holder1 = activeConnectionHolder(mock(Connection.class));
        final ConnectionHolder holder2 = activeConnectionHolder(mock(Connection.class));

        // 1. nestedScopeStarted when no synchronization is active (current == null):
        //    a) savepointHeld == false, owner.synchronization() == null
        //    b) savepointHeld == true, owner.synchronization() == null
        //    c) savepointHeld == true, owner.synchronization() instanceof SpringRollbackActions
        final Object tx1 = new Object();
        final Object tx2 = new Object();
        final var ownerNoSync = SpringTransactionOwners.began(tx1, holder1, () -> false, "tx-no-sync");
        final var ownerWithSync = SpringTransactionOwners.began(tx2, holder2, () -> false, "tx-with-sync");
        final var outerActions = new JdbcUtil.SpringRollbackActions();
        ownerWithSync.attachSynchronization(outerActions);

        JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerNoSync, new Object(), false);
        JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerNoSync, new Object(), true);
        JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerWithSync, new Object(), true);
        JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerWithSync, new Object(), false);

        // 2. savepointRollback on untracked SpringRollbackActions when log == null, and with another tracked owner
        //    whose rollbackToKnownSavepoint returns false (log == null and unknown savepoint).
        TransactionSynchronizationManager.bindResource(ds2, holder2);
        try {
            final var untrackedEmpty = new JdbcUtil.SpringRollbackActions();
            untrackedEmpty.savepointRollback(new Object()); // owner == null && log == null; outerActions has log != null but unknown sp

            // Another owner with empty log (log == null inside rollbackToKnownSavepoint).
            final var ownerEmptySync = SpringTransactionOwners.began(new Object(), holder1, () -> false, "tx-empty-sync");
            final var emptySync = new JdbcUtil.SpringRollbackActions();
            ownerEmptySync.attachSynchronization(emptySync);
            TransactionSynchronizationManager.bindResource(ds1, holder1);
            untrackedEmpty.savepointRollback(new Object());
            ownerEmptySync.completed();
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(ds1);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds2);
        }

        // 3. Reentrant nested begins sharing a savepoint candidate (L17208):
        TransactionSynchronizationManager.initSynchronization();
        try {
            final var innerOwner = SpringTransactionOwners.began(new Object(), holder1, () -> false, "inner");
            final var sync = JdbcUtil.SpringRollbackActions.registerFirst(innerOwner);
            final Object outerScope = new Object();
            final Object innerScope = new Object();
            final Object sp1 = new Object();
            JdbcUtil.SpringRollbackActions.preparingNestedScope(ownerWithSync, outerScope);
            JdbcUtil.SpringRollbackActions.preparingNestedScope(ownerNoSync, innerScope);
            sync.savepoint(sp1);
            // Finish innerScope: prunes shared candidate sp1 from outerScope's prior.latest (prior.latest becomes null).
            JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerNoSync, innerScope, true);
            JdbcUtil.SpringRollbackActions.nestedScopeStarted(ownerWithSync, outerScope, false);
            innerOwner.completed();
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }

        // 4. afterCompletion(STATUS_ROLLED_BACK) with log == null, and afterCompletion(STATUS_UNKNOWN)
        //    with unbound key, non-rollback-only holder, and rollback-only holder (L17471, L17493).
        final var noLogSync = new JdbcUtil.SpringRollbackActions();
        noLogSync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        final AtomicInteger ranUnbound = new AtomicInteger();
        final AtomicInteger ranNotRollbackOnly = new AtomicInteger();
        final AtomicInteger ranRollbackOnly = new AtomicInteger();
        final DataSource dsUnbound = mock(DataSource.class);
        final ConnectionHolder notRoHolder = new ConnectionHolder(mock(Connection.class));
        final ConnectionHolder roHolder = new ConnectionHolder(mock(Connection.class));
        roHolder.setRollbackOnly();

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.bindResource(ds1, notRoHolder);
        TransactionSynchronizationManager.bindResource(ds2, roHolder);
        try {
            final var sync = JdbcUtil.SpringRollbackActions.registerFirst(null);
            assertTrue(JdbcUtil.registerSpringRollbackAction(dsUnbound, ranUnbound::incrementAndGet));
            assertTrue(JdbcUtil.registerSpringRollbackAction(ds1, ranNotRollbackOnly::incrementAndGet));
            assertTrue(JdbcUtil.registerSpringRollbackAction(ds2, ranRollbackOnly::incrementAndGet));
            sync.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);
            assertEquals(0, ranUnbound.get());
            assertEquals(0, ranNotRollbackOnly.get());
            assertEquals(1, ranRollbackOnly.get());
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(ds1);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds2);
        }

        ownerNoSync.completed();
        ownerWithSync.completed();
    }

    @Test
    void registerEnclosingTransactionRollbackAction_coversIgnoringUnownedNullActionAndInactiveSync() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(false);
        final ConnectionHolder holder = activeConnectionHolder(conn);

        // Outside any transaction (not owned).
        assertNull(JdbcUtil.registerEnclosingTransactionRollbackAction(ds, () -> () -> {
        }));

        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            // Spring ignored on thread.
            assertNull(JdbcUtil.callIgnoringSpringTransaction(() -> JdbcUtil.registerEnclosingTransactionRollbackAction(ds, () -> () -> {
            })));

            // Owned by Spring transaction, but synchronization is inactive -> registerSpringRollbackAction returns false.
            assertNull(JdbcUtil.registerEnclosingTransactionRollbackAction(ds, () -> () -> {
            }));

            // Owned by Spring transaction with active synchronization, but supplier returns null.
            TransactionSynchronizationManager.initSynchronization();
            assertNull(JdbcUtil.registerEnclosingTransactionRollbackAction(ds, () -> null));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
        }
    }

    @Test
    void springSuspensionBindingAndAfterCommit_coverRemainingBranches() throws SQLException {
        // 1. doNotUseSpringTransactional: repeated calls (changed == false) for both true and false.
        try {
            JdbcUtil.doNotUseSpringTransactional(false); // already false -> changed == false
            JdbcUtil.doNotUseSpringTransactional(true);
            JdbcUtil.doNotUseSpringTransactional(true); // already true -> changed == false
        } finally {
            JdbcUtil.doNotUseSpringTransactional(false);
        }

        // 2. suspendSpringTransactional(null) and while ignoring Spring; isSpringTransactionalUsed(null) while suspended;
        //    resumeSpringTransactional with unknown key; multi-source suspension resource match/mismatch.
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final ConnectionHolder h1 = new ConnectionHolder(mock(Connection.class));
        final ConnectionHolder h2 = new ConnectionHolder(mock(Connection.class));
        final ConnectionHolder h3 = new ConnectionHolder(mock(Connection.class));

        assertNull(JdbcUtil.suspendSpringTransactional(null));
        assertNull(JdbcUtil.callIgnoringSpringTransaction(() -> JdbcUtil.suspendSpringTransactional(ds1)));

        TransactionSynchronizationManager.bindResource(ds1, h1);
        TransactionSynchronizationManager.bindResource(ds2, h2);
        DataSource key1 = null;
        DataSource key2 = null;
        try {
            key1 = JdbcUtil.suspendSpringTransactional(ds1);
            key2 = JdbcUtil.suspendSpringTransactional(ds2);
            assertTrue(JdbcUtil.isSpringTransactionalUsed(null));

            // Resume unknown key while suspended map is non-empty (suspension == null).
            JdbcUtil.resumeSpringTransactional(mock(DataSource.class));

            // Bind h2 (which is suspended under ds2) to ds1: ds1's suspension holds h1 (not h2),
            // suspended.size() > 1, loop finds other suspension (ds2) containing h2 -> returns false!
            TransactionSynchronizationManager.unbindResource(ds1);
            TransactionSynchronizationManager.bindResource(ds1, h2);
            assertFalse(JdbcUtil.isSpringTransactionalUsed(ds1));

            // Bind h3 (neither suspended under ds1 nor ds2) to ds1 -> loop checks other != suspension and returns true!
            TransactionSynchronizationManager.unbindResource(ds1);
            TransactionSynchronizationManager.bindResource(ds1, h3);
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds1));
        } finally {
            if (key1 != null) {
                JdbcUtil.resumeSpringTransactional(key1);
            }
            if (key2 != null) {
                JdbcUtil.resumeSpringTransactional(key2);
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(ds1);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds2);
        }

        // 3. SpringBinding.captureTargets() and resourceFor(ds) branches.
        final DataSource leaf = mock(DataSource.class);
        final TransactionAwareDataSourceProxy innerProxy = new TransactionAwareDataSourceProxy(leaf);
        final TransactionAwareDataSourceProxy outerProxy = new TransactionAwareDataSourceProxy(innerProxy);
        final Object directRes = new Object();
        final Object targetRes = new Object();

        // source == key -> early return; resourceFor(other) returns null when targets == null.
        final var sameKeyBinding = new JdbcUtil.SpringBinding(leaf, leaf, directRes);
        sameKeyBinding.captureTargets();
        assertSame(directRes, sameKeyBinding.resourceFor(leaf));
        assertNull(sameKeyBinding.resourceFor(ds1));

        // directResource mismatch -> early return.
        final var mismatchBinding = new JdbcUtil.SpringBinding(outerProxy, leaf, directRes);
        mismatchBinding.captureTargets();
        assertNull(mismatchBinding.resourceFor(leaf));

        // Happy multi-proxy capture: captures innerProxy and leaf (targets.containsKey(leaf) breaks loop),
        // second captureTargets() hits targets != null early return.
        TransactionSynchronizationManager.bindResource(outerProxy, directRes);
        TransactionSynchronizationManager.bindResource(leaf, targetRes);
        try {
            final var multiBinding = new JdbcUtil.SpringBinding(outerProxy, leaf, directRes);
            multiBinding.captureTargets();
            multiBinding.captureTargets(); // targets != null
            assertSame(directRes, multiBinding.resourceFor(outerProxy));
            assertSame(targetRes, multiBinding.resourceFor(leaf));
            assertNull(multiBinding.resourceFor(innerProxy));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(outerProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(leaf);
        }

        // Self-loop proxy (current == source breaks loop) and null-target proxy (current == null breaks loop).
        final TransactionAwareDataSourceProxy selfLoopProxy = new TransactionAwareDataSourceProxy();
        selfLoopProxy.setTargetDataSource(selfLoopProxy);
        TransactionSynchronizationManager.bindResource(selfLoopProxy, directRes);
        TransactionSynchronizationManager.bindResource(leaf, targetRes);
        try {
            final var selfBinding = new JdbcUtil.SpringBinding(selfLoopProxy, leaf, directRes);
            selfBinding.captureTargets();
            assertSame(targetRes, selfBinding.resourceFor(leaf));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(selfLoopProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(leaf);
        }

        final TransactionAwareDataSourceProxy nullTargetProxy = new TransactionAwareDataSourceProxy();
        TransactionSynchronizationManager.bindResource(nullTargetProxy, directRes);
        TransactionSynchronizationManager.bindResource(leaf, targetRes);
        try {
            final var nullTargetBinding = new JdbcUtil.SpringBinding(nullTargetProxy, leaf, directRes);
            nullTargetBinding.captureTargets();
            assertSame(targetRes, nullTargetBinding.resourceFor(leaf));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(nullTargetProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(leaf);
        }

        // 4. localSpringBinding catching LinkageError from TransactionSynchronizationManager.getResourceMap().
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(ds1.getConnection()).thenReturn(conn);
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic(TransactionSynchronizationManager.class, CALLS_REAL_METHODS)) {
            tsm.when(TransactionSynchronizationManager::getResourceMap).thenThrow(new LinkageError("partial spring"));
            try (SqlTransaction tx = JdbcUtil.beginTransaction(ds1)) {
                tx.rollback();
            }
        }

        // 5. runAfterCommit when tran == null and Spring is ignored (L18798).
        final AtomicInteger ran = new AtomicInteger();
        JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.runAfterCommit(ds1, "k", ran::incrementAndGet));
        assertEquals(1, ran.get());
    }
}
