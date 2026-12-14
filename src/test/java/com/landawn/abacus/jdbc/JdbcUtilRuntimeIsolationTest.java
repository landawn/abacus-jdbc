package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.AbstractTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.jdbc.JdbcUtil.SpringRollbackActions;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.MemberRemoval;
import net.bytebuddy.matcher.ElementMatchers;

@Tag("base-test")
class JdbcUtilRuntimeIsolationTest {

    @ParameterizedTest(name = "Spring JDBC present = {0}")
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void localTransactionsRemainIndependentOfAbsentOrIncompleteSpring(final boolean jdbcPresent) throws Exception {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);

        // Load fresh copies of the library and the caller, keeping the JDBC interfaces and mocks shared.
        try (var loader = new IsolatedJdbcLoader(jdbcPresent)) {
            if (jdbcPresent) {
                assertSame(loader, Class.forName(DataSourceUtils.class.getName(), false, loader).getClassLoader());
            }
            final Class<?> caller = Class.forName(LocalCaller.class.getName(), true, loader);
            final var probe = (Consumer<DataSource>) caller.getConstructor().newInstance();
            probe.accept(source);
        }

        verify(source).getConnection();
        verify(connection).commit();
        verify(connection).close();
    }

    @ParameterizedTest(name = "Spring API without {0}")
    @ValueSource(strings = { "isTransactionActive", "setConnection", "savepoint", "getSavepoint" })
    @SuppressWarnings("unchecked")
    void missingSpringMethods_preserveResourceAndSavepointOwnership(final String missing) throws Exception {
        final Class<?> api = switch (missing) {
            case "savepoint" -> TransactionSynchronization.class;
            case "getSavepoint" -> AbstractTransactionStatus.class;
            default -> ConnectionHolder.class;
        };
        // Model a Spring API variant in a child loader. The application's Spring classes are untouched.
        final String[] methods = "savepoint".equals(missing) ? new String[] { "savepoint", "savepointRollback" } : new String[] { missing };
        final byte[] definition = new ByteBuddy().redefine(api).visit(new MemberRemoval().stripMethods(ElementMatchers.namedOneOf(methods))).make().getBytes();

        try (var loader = new IsolatedJdbcLoader(true, Map.of(api.getName(), definition))) {
            assertSame(loader, Class.forName(api.getName(), false, loader).getClassLoader());
            final Class<?> caller = Class.forName(SpringCaller.class.getName(), true, loader);
            ((Consumer<String>) caller.getConstructor().newInstance()).accept(missing);
        }
    }

    public static final class SpringCaller implements Consumer<String> {
        @Override
        public void accept(final String missing) {
            assertTrue(JdbcUtil.isInSpring);
            switch (missing) {
                case "setConnection", "isTransactionActive" -> checkConnectionOwnership(missing);
                case "savepoint", "getSavepoint" -> checkNestedRollback("getSavepoint".equals(missing));
                default -> throw new AssertionError(missing);
            }
        }

        private static void checkConnectionOwnership(final String missing) {
            final DataSource source = mock(DataSource.class);
            final Connection connection = mock(Connection.class);
            final ConnectionHolder holder = new ConnectionHolder(connection);
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                if ("isTransactionActive".equals(missing)) {
                    assertTrue(JdbcUtil.mayRunInTransaction(source));
                    assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder));
                    final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> JdbcUtil.isInTransaction(source));
                    assertTrue(failure.getMessage().contains("isTransactionActive"), failure::getMessage);
                } else {
                    JdbcUtil.detachAbortedSpringConnection(connection, source);
                    assertSame(connection, holder.getConnection());
                    assertDoesNotThrow(() -> verify(connection, never()).close());
                }
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        private static void checkNestedRollback(final boolean callbacksAvailable) {
            final var owner = new SpringTransactionOwners.Owner(() -> false, "nested");
            final List<String> calls = new ArrayList<>();
            final Object source = new Object();
            final Object scope = new Object();
            TransactionSynchronizationManager.initSynchronization();
            try {
                final SpringRollbackActions actions = SpringRollbackActions.registerFirst(owner);
                assertTrue(SpringRollbackActions.register(source, () -> calls.add("outer")));
                SpringRollbackActions.preparingNestedScope(owner, scope);
                if (callbacksAvailable) {
                    // Without getSavepoint() the held savepoint cannot be distinguished from a manual one.
                    actions.savepoint(new Object());
                    actions.savepoint(new Object());
                }
                SpringRollbackActions.nestedScopeStarted(owner, scope, true);
                assertTrue(SpringRollbackActions.register(source, () -> calls.add("nested")));

                actions.nestedScopeRolledBack(scope);
                assertTrue(calls.isEmpty());
                actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                assertEquals(List.of("nested", "outer"), calls);
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }

    @Test
    void rejectedAsyncSubmission_closesAutomaticQueriesAndPreservesCleanupErrors() throws Exception {
        final var sharedPool = JdbcUtil.asyncExecutor.getExecutor();
        try (var loader = new IsolatedJdbcLoader(false)) {
            final Class<?> caller = Class.forName(AsyncCaller.class.getName(), true, loader);
            assertSame(loader, caller.getClassLoader());
            assertSame(loader, Class.forName(JdbcUtil.class.getName(), false, loader).getClassLoader());
            ((Runnable) caller.getConstructor().newInstance()).run();
        }
        assertSame(sharedPool, JdbcUtil.asyncExecutor.getExecutor());
    }

    public static final class AsyncCaller implements Runnable {
        @Override
        public void run() {
            final ExecutorService pool = (ExecutorService) JdbcUtil.asyncExecutor.getExecutor();
            try {
                JdbcUtil.asyncExecutor.shutdown();
                final PreparedStatement owned = mock(PreparedStatement.class);
                final PreparedStatement retained = mock(PreparedStatement.class);
                final IllegalStateException cleanup = new IllegalStateException("close failed");
                final PreparedQuery automatic = new PreparedQuery(owned).onClose(() -> {
                    throw cleanup;
                });

                final IllegalStateException rejected = assertThrows(IllegalStateException.class, () -> automatic.callAsync(q -> 1));
                assertTrue(rejected.getMessage().contains("shut down"), rejected::getMessage);
                assertArrayEquals(new Throwable[] { cleanup }, rejected.getSuppressed());
                assertDoesNotThrow(() -> verify(owned).close());

                try (PreparedQuery reusable = new PreparedQuery(retained).closeAfterExecution(false)) {
                    assertThrows(IllegalStateException.class, () -> reusable.runAsync(q -> {
                        throw new AssertionError("rejected task was run");
                    }));
                    assertDoesNotThrow(() -> verify(retained, never()).close());
                }
                assertDoesNotThrow(() -> verify(retained).close());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    public static final class LocalCaller implements Consumer<DataSource> {
        @Override
        public void accept(final DataSource source) {
            assertFalse(JdbcUtil.isInSpring);
            final Connection left = mock(Connection.class);
            assertTrue(DataTransferUtil.isSameConnection(left, left));
            assertFalse(DataTransferUtil.isSameConnection(left, mock(Connection.class)));
            assertSame(source, JdbcUtil.dataSourceOutsideSpringTransaction(source));
            assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
            assertNull(JdbcUtil.boundSpringResource(source));
            assertNull(JdbcUtil.suspendSpringTransactional(source));
            assertNull(JdbcUtil.springResourceRecordingCompletion(source));
            assertFalse(JdbcUtil.hasSpringTransactionCompleted(new Object()));
            assertFalse(JdbcUtil.registerSpringRollbackAction(source, () -> {
                throw new AssertionError("no Spring transaction");
            }));
            JdbcUtil.doNotUseSpringTransactional(true);
            JdbcUtil.doNotUseSpringTransactional(false);
            assertNull(Jdbc.HandlerFactory.get("unregistered"));
            assertNull(Jdbc.HandlerFactory.get(EmptyHandler.class));
            final var handler = Jdbc.HandlerFactory.getOrCreate(EmptyHandler.class);
            try {
                assertTrue(handler instanceof EmptyHandler);
                assertSame(handler, Jdbc.HandlerFactory.get(EmptyHandler.class));
            } finally {
                Jdbc.HandlerFactory.unregister(EmptyHandler.class.getName());
            }

            assertDoesNotThrow(() -> {
                final SqlTransaction transaction = JdbcUtil.beginTransaction(source, IsolationLevel.READ_COMMITTED);
                try {
                    assertTrue(JdbcUtil.isInTransaction(source));
                    assertTrue(JdbcUtil.callIgnoringSpringTransaction(() -> JdbcUtil.isInTransaction(source)));
                    transaction.commit();
                } finally {
                    transaction.rollbackIfNotCommitted();
                }
                assertFalse(JdbcUtil.isInTransaction(source));
            });
        }
    }

    private static final class IsolatedJdbcLoader extends URLClassLoader {
        private final boolean jdbcPresent;
        private final Map<String, byte[]> springTypes;

        IsolatedJdbcLoader(final boolean jdbcPresent) {
            this(jdbcPresent, Map.of());
        }

        IsolatedJdbcLoader(final boolean jdbcPresent, final Map<String, byte[]> springTypes) {
            super(new URL[] { location(JdbcUtil.class), location(LocalCaller.class), location(DataSourceUtils.class),
                    location(TransactionSynchronization.class) }, JdbcUtil.class.getClassLoader());
            this.jdbcPresent = jdbcPresent;
            this.springTypes = springTypes;
        }

        private static URL location(final Class<?> type) {
            return type.getProtectionDomain().getCodeSource().getLocation();
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            final boolean springJdbc = jdbcPresent && name.startsWith("org.springframework.jdbc.");
            final boolean springTx = !springTypes.isEmpty() && name.startsWith("org.springframework.transaction.");
            if (springTypes.isEmpty() && !springJdbc && name.startsWith("org.springframework.")) {
                throw new ClassNotFoundException(name);
            }
            if (!springJdbc && !springTx && !name.startsWith("com.landawn.abacus.jdbc.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    final byte[] definition = springTypes.get(name);
                    type = definition == null ? findClass(name) : defineClass(name, definition, 0, definition.length);
                }
                if (resolve) {
                    resolveClass(type);
                }
                return type;
            }
        }
    }
}
