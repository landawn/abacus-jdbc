package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * The wrap-up of a DAO method (its handlers' {@code afterInvoke}, the cache update after a {@code @RefreshCache} write, the
 * put-back of generated IDs after a failed insert) keeps the method's failure primary, unless the wrap-up throws a
 * {@link VirtualMachineError}: that propagates, with the method's failure attached as suppressed. Before, the
 * {@code StackOverflowError} of a handler or a custom {@link Jdbc.DaoCache} was attached as suppressed to an ordinary
 * {@code SQLException}, and an undeclared {@link InterruptedException} attached as suppressed lost the thread's interrupt
 * request.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DaoImplWrapUpFailureTest extends TestBase {

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;

    @BeforeAll
    void createDatabase() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_impl_wrap_up_failure_" + System.nanoTime());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE wu_row (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        }
    }

    @AfterAll
    void closeDatabase() throws SQLException {
        if (keeper != null) {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }
    }

    @BeforeEach
    void clearBefore() throws SQLException {
        clearInterruptFlagAndRows();
    }

    @AfterEach
    void clearAfter() throws SQLException {
        clearInterruptFlagAndRows();
    }

    private void clearInterruptFlagAndRows() throws SQLException {
        Thread.interrupted();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("DELETE FROM wu_row");
        }
    }

    private String invoke(final WrapUpHandlerDao dao, final boolean nested, final Plan plan) {
        return nested ? dao.outer(plan) : dao.inner(plan);
    }

    // A handler's afterInvoke throws a StackOverflowError while the method fails: the error propagates, holding the method's
    // failure as suppressed. Nested: the inner call runs inside the outer DAO method (the other wrap-up branch).
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void afterInvokeVirtualMachineError_propagatesOverTheMethodFailure(final boolean nested) {
        final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
        final Plan plan = new Plan();
        plan.methodFailure = new IllegalStateException("method failed");
        plan.lastAfterFailure = new StackOverflowError("afterInvoke failed");

        final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> invoke(dao, nested, plan));

        assertSame(plan.lastAfterFailure, thrown);
        assertArrayEquals(new Throwable[] { plan.methodFailure }, thrown.getSuppressed());
        assertEquals(0, plan.methodFailure.getSuppressed().length);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // The method succeeds; the later afterInvoke (of the first handler, run last) throws a StackOverflowError after an earlier
    // afterInvoke failed: the error propagates, holding the earlier failure as suppressed.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void laterAfterInvokeVirtualMachineError_propagatesOverAnEarlierAfterInvokeFailure(final boolean nested) {
        final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
        final Plan plan = new Plan();
        plan.lastAfterFailure = new IllegalStateException("last afterInvoke failed");
        plan.firstAfterFailure = new StackOverflowError("first afterInvoke failed");

        final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> invoke(dao, nested, plan));

        assertSame(plan.firstAfterFailure, thrown);
        assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
    }

    // An afterInvoke throws an undeclared InterruptedException while the method fails: the method's failure stays primary
    // and the interrupt request, carried by the suppressed exception, is re-asserted on the thread.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void afterInvokeInterruptedException_isSuppressedAndReassertsTheInterrupt(final boolean nested) {
        final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
        final Plan plan = new Plan();
        plan.methodFailure = new IllegalStateException("method failed");
        plan.lastAfterFailure = new InterruptedException("afterInvoke interrupted");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> invoke(dao, nested, plan));

        assertSame(plan.methodFailure, thrown);
        assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
        assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");
    }

    // Ordinary afterInvoke failures keep their order: the method's failure stays primary (unchanged behaviour).
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void ordinaryAfterInvokeFailure_staysSuppressedOnTheMethodFailure(final boolean nested) {
        final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
        final Plan plan = new Plan();
        plan.methodFailure = new IllegalStateException("method failed");
        plan.lastAfterFailure = new IllegalArgumentException("afterInvoke failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> invoke(dao, nested, plan));

        assertSame(plan.methodFailure, thrown);
        assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // A custom cache's update after a failed @RefreshCache write throws a StackOverflowError: the error propagates, holding
    // the write's failure as suppressed.
    @Test
    void cacheUpdateVirtualMachineError_propagatesOverTheWriteFailure() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        assertEquals(1, dao.insertRaw(1L, "first"));

        final StackOverflowError updateFailure = new StackOverflowError("cache update failed");
        cache.updateFailure = updateFailure;

        // A duplicate key: the write fails, then the cache update.
        final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> dao.insertRaw(1L, "duplicate"));

        assertSame(updateFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException, String.valueOf(thrown.getSuppressed()[0]));
        assertFalse(Arrays.asList(thrown.getSuppressed()[0].getSuppressed()).contains(updateFailure));
    }

    // The same with an undeclared InterruptedException: the write's failure stays primary and the interrupt is re-asserted.
    @Test
    void cacheUpdateInterruptedException_isSuppressedAndReassertsTheInterrupt() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        assertEquals(1, dao.insertRaw(1L, "first"));

        final InterruptedException updateFailure = new InterruptedException("cache update interrupted");
        cache.updateFailure = updateFailure;

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.insertRaw(1L, "duplicate"));

        assertTrue(Arrays.asList(thrown.getSuppressed()).contains(updateFailure), Arrays.toString(thrown.getSuppressed()));
        assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");
    }

    // A successful write: the cache update's failure propagates (unchanged behaviour).
    @Test
    void cacheUpdateFailureAfterASuccessfulWrite_propagates() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        final IllegalStateException updateFailure = new IllegalStateException("cache update failed");
        cache.updateFailure = updateFailure;

        assertSame(updateFailure, assertThrows(IllegalStateException.class, () -> dao.insertRaw(2L, "second")));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // The put-back of the IDs generated for a failed insert throws a StackOverflowError: the error propagates, holding the
    // insert's failure as suppressed.
    @Test
    void generatedIdRestoreVirtualMachineError_propagatesOverTheInsertFailure() throws Exception {
        final Method restoreGeneratedIds = restoreGeneratedIdsMethod();
        final SQLException insertFailure = new SQLException("insert failed");
        final StackOverflowError restoreFailure = new StackOverflowError("ID setter failed");

        final InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> restoreGeneratedIds.invoke(null, (Runnable) () -> {
            throw restoreFailure;
        }, insertFailure));

        assertSame(restoreFailure, e.getCause());
        assertArrayEquals(new Throwable[] { insertFailure }, restoreFailure.getSuppressed());
        assertEquals(0, insertFailure.getSuppressed().length);
    }

    // The insert's own failure is a VirtualMachineError: it stays primary, the restore's error suppressed on it.
    @Test
    void generatedIdRestoreVirtualMachineError_staysSuppressedOnAVirtualMachineError() throws Exception {
        final OutOfMemoryError insertFailure = new OutOfMemoryError("insert failed");
        final StackOverflowError restoreFailure = new StackOverflowError("ID setter failed");

        restoreGeneratedIdsMethod().invoke(null, (Runnable) () -> {
            throw restoreFailure;
        }, insertFailure);

        assertArrayEquals(new Throwable[] { restoreFailure }, insertFailure.getSuppressed());
    }

    // An undeclared InterruptedException of the put-back is suppressed on the insert's failure and re-asserts the interrupt;
    // the insert's own failure rethrown by the put-back is not attached to itself.
    @Test
    void generatedIdRestoreInterruptedException_isSuppressedAndReassertsTheInterrupt() throws Exception {
        final Method restoreGeneratedIds = restoreGeneratedIdsMethod();
        final SQLException insertFailure = new SQLException("insert failed");
        final InterruptedException restoreFailure = new InterruptedException("ID setter interrupted");

        restoreGeneratedIds.invoke(null, (Runnable) () -> {
            throw sneaky(restoreFailure);
        }, insertFailure);

        assertArrayEquals(new Throwable[] { restoreFailure }, insertFailure.getSuppressed());
        assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");

        final SQLException sameFailure = new SQLException("insert failed");

        restoreGeneratedIds.invoke(null, (Runnable) () -> {
            throw sneaky(sameFailure);
        }, sameFailure);

        assertEquals(0, sameFailure.getSuppressed().length);
    }

    private static Method restoreGeneratedIdsMethod() throws NoSuchMethodException {
        final Method method = DaoImpl.class.getDeclaredMethod("restoreGeneratedIds", Runnable.class, Throwable.class);
        method.setAccessible(true);
        return method;
    }

    @SuppressWarnings("unchecked")
    static <E extends Throwable> RuntimeException sneaky(final Throwable e) throws E {
        throw (E) e;
    }

    public static final class Plan {
        Throwable methodFailure;
        Throwable firstAfterFailure;
        Throwable lastAfterFailure;
    }

    @Handler(qualifier = "FIRST", filter = { "outer", "inner" })
    @Handler(qualifier = "LAST", filter = { "outer", "inner" })
    public interface WrapUpHandlerDao extends UncheckedCrudDao<WuRow, Long, WrapUpHandlerDao> {
        PlanHandler FIRST = new PlanHandler(true);
        PlanHandler LAST = new PlanHandler(false);

        default String outer(final Plan plan) {
            return inner(plan);
        }

        default String inner(final Plan plan) {
            if (plan.methodFailure != null) {
                throw sneaky(plan.methodFailure);
            }

            return "ok";
        }
    }

    /** Throws the failure the plan names for it, from the afterInvoke of the inner method only. */
    public static final class PlanHandler implements Jdbc.Handler<WrapUpHandlerDao> {
        private final boolean first;

        PlanHandler(final boolean first) {
            this.first = first;
        }

        @Override
        public void afterInvoke(final Object result, final WrapUpHandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            final Plan plan = (Plan) args[0];
            final Throwable failure = first ? plan.firstAfterFailure : plan.lastAfterFailure;

            if (signature._1.getName().equals("inner") && failure != null) {
                throw sneaky(failure);
            }
        }
    }

    @CacheResult(enabled = true)
    public interface RefreshDao extends UncheckedNonUpdateCrudDao<WuRow, Long, RefreshDao> {
        @RefreshCache
        @Query("INSERT INTO wu_row (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);
    }

    /** A custom cache whose update throws the configured failure, also an undeclared checked exception. */
    static final class FailingUpdateCache implements Jdbc.DaoCache {
        private final Map<String, Object> store = new ConcurrentHashMap<>();
        volatile Throwable updateFailure;

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return store.get(defaultCacheKey);
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            store.put(defaultCacheKey, result);
            return true;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return put(defaultCacheKey, result, daoProxy, args, methodSignature);
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if (updateFailure != null) {
                throw sneaky(updateFailure);
            }

            store.clear();
        }
    }

    @Table("wu_row")
    public static class WuRow {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
