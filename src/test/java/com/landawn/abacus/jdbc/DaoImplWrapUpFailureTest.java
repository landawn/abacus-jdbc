package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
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
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

/**
 * The wrap-up of a DAO method (its handlers' {@code afterInvoke}, the cache update after a {@code @RefreshCache} write, the
 * put-back of generated IDs after a failed insert) keeps the method's failure primary, unless the wrap-up throws a
 * {@link VirtualMachineError}: that propagates, with the method's failure attached as suppressed. Before, the
 * {@code StackOverflowError} of a handler or a custom {@link Jdbc.DaoCache} was attached as suppressed to an ordinary
 * {@code SQLException}, and an undeclared {@link InterruptedException} attached as suppressed lost the thread's interrupt
 * request.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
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

    @Test
    void failedRefreshClosesTheQueryThatTheCallerCannotReceive() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        cache.updateFailure = new IllegalStateException("cache update failed");
        final IllegalStateException closeFailure = new IllegalStateException("query close failed");

        assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.openAndRefresh(() -> {
            throw closeFailure;
        })));
        assertArrayEquals(new Throwable[] { closeFailure }, cache.updateFailure.getSuppressed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedImmediateRefreshStillRegistersTheAfterCommitInvalidation(final boolean localScope) throws SQLException {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final Jdbc.DaoCache shared = localScope ? Jdbc.DaoCache.createByMap() : cache;
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(shared).build());

        try (JdbcUtil.DaoCacheScope ignored = localScope ? JdbcUtil.openDaoCacheScope(cache) : null) {
            assertEquals(0, dao.countRows());
            assertEquals(1, cache.store.size());
            final AtomicInteger closed = new AtomicInteger();

            try (SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource)) {
                cache.updateFailure = new IllegalStateException("cache temporarily unavailable");
                assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.insertAndOpenQuery(closed::incrementAndGet)));
                assertEquals(1, closed.get());
                cache.updateFailure = null;
                transaction.commit();
            }

            assertEquals(1, dao.countRows(), "the committed row must invalidate the cached count");
        }
    }

    @Test
    void neitherCacheStoresAnErasedSingleUseResult() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

        assertNotSame(dao.getIterator(), dao.getIterator());
        assertNotSame(dao.getWrappedIterator().get(), dao.getWrappedIterator().get());
        assertTrue(cache.store.isEmpty());
        try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope(cache)) {
            assertNotSame(dao.getIterator(), dao.getIterator());
            assertNotSame(dao.getWrappedIterator().get(), dao.getWrappedIterator().get());
            assertTrue(cache.store.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void bothCachesLeaveEachCallerAFreshInput(final boolean local) throws IOException {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

        try (JdbcUtil.DaoCacheScope ignored = local ? JdbcUtil.openDaoCacheScope(cache) : null) {
            for (int call = 0; call < 2; call++) {
                try (InputStream bytes = dao.getBytes();
                     StringReader reader = dao.getText().get().get()) {
                    assertEquals(42, bytes.read());
                    assertEquals('x', reader.read());
                }
            }
            assertTrue(cache.store.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "connection", "statement", "cursor", "blob", "clob", "array", "xml", "ref" })
    void neitherCacheSharesAJdbcHandle(final String kind) {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

        assertNotSame(dao.getHandle(kind).get(), dao.getHandle(kind).get());
        try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope(cache)) {
            assertNotSame(dao.getHandle(kind).get(), dao.getHandle(kind).get());
        }
        assertTrue(cache.store.isEmpty());
    }

    @Test
    void holderCannotHideAnUndeliveredLiveResult() {
        final FailingUpdateCache cache = new FailingUpdateCache();
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        final AtomicInteger closed = new AtomicInteger();

        assertThrows(UnsupportedOperationException.class, () -> dao.inTransaction(closed::incrementAndGet));
        assertEquals(1, closed.get());

        cache.updateFailure = new IllegalStateException("cache update failed");
        assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.openWrappedQuery(closed::incrementAndGet)));
        assertEquals(2, closed.get());
    }

    @Test
    void transactionRejectsAndClosesAnErasedLazyResultBeforeCommit() throws SQLException {
        final RefreshDao dao = JdbcUtil.createDao(RefreshDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        final AtomicInteger closed = new AtomicInteger();

        assertThrows(UnsupportedOperationException.class, () -> dao.insertAndStream(closed::incrementAndGet));
        assertEquals(1, closed.get());
        try (Statement statement = keeper.createStatement();
             java.sql.ResultSet rows = statement.executeQuery("SELECT * FROM wu_row")) {
            assertFalse(rows.next());
        }
    }

    @Test
    void aPreparedQueryCannotBeCachedOrLeaveAnInvocationOwnedTransaction() {
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(CachedQueryDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(TransactionalQueryDao.class, dataSource));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedNestedCommitClosesAnUndeliveredMandatoryQuery(final boolean logged) throws SQLException {
        final javax.sql.DataSource source = spy(dataSource);
        final MandatoryQueryDao dao = JdbcUtil.createDao(MandatoryQueryDao.class, source);
        final SQLException restoreFailure = new SQLException("driver rejects restoring isolation");
        final IllegalStateException closeFailure = new IllegalStateException("query close failed");
        final AtomicInteger closed = new AtomicInteger();
        final Runnable onClose = () -> {
            closed.incrementAndGet();
            throw closeFailure;
        };

        try (Connection connection = spy(dataSource.getConnection())) {
            doReturn(connection).when(source).getConnection();
            doThrow(restoreFailure).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            try (SqlTransaction ignored = JdbcUtil.beginTransaction(source)) {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
                    if (logged) {
                        dao.loggedQuery(onClose);
                    } else {
                        dao.query(onClose);
                    }
                });

                assertSame(restoreFailure, thrown.getCause());
                assertEquals(1, closed.get());
                assertTrue(Arrays.asList(thrown.getSuppressed()).contains(closeFailure));
            }
        }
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
        @Query("SELECT COUNT(*) FROM wu_row")
        int countRows();

        @RefreshCache
        default PreparedQuery insertAndOpenQuery(final Runnable cleanup) throws SQLException {
            prepareQuery("INSERT INTO wu_row (id, name) VALUES (1, 'first')").update();
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        @RefreshCache
        @Query("INSERT INTO wu_row (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);

        @RefreshCache
        default PreparedQuery openAndRefresh(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        default Object getIterator() {
            return java.util.List.of(1).iterator();
        }

        default java.util.Optional<java.util.Iterator<Integer>> getWrappedIterator() {
            return java.util.Optional.of(java.util.List.of(1).iterator());
        }

        default InputStream getBytes() {
            return new ByteArrayInputStream(new byte[] { 42 });
        }

        default u.Optional<java.util.Optional<StringReader>> getText() {
            return u.Optional.of(java.util.Optional.of(new StringReader("x")));
        }

        default u.Nullable<Object> getHandle(final String kind) {
            return u.Nullable.of(switch (kind) {
                case "connection" -> mock(Connection.class);
                case "statement" -> mock(Statement.class);
                case "cursor" -> mock(java.sql.ResultSet.class);
                case "blob" -> mock(java.sql.Blob.class);
                case "clob" -> mock(java.sql.Clob.class);
                case "array" -> mock(java.sql.Array.class);
                case "xml" -> mock(java.sql.SQLXML.class);
                case "ref" -> mock(java.sql.Ref.class);
                default -> throw new AssertionError(kind);
            });
        }

        @Transactional
        default u.Nullable<PreparedQuery> inTransaction(final Runnable cleanup) throws SQLException {
            return u.Nullable.of(prepareQuery("SELECT 1").onClose(cleanup));
        }

        @RefreshCache
        default u.Optional<PreparedQuery> openWrappedQuery(final Runnable cleanup) throws SQLException {
            return u.Optional.of(prepareQuery("SELECT 1").onClose(cleanup));
        }

        @Transactional
        default Object insertAndStream(final Runnable cleanup) {
            insertRaw(1L, "rolled back");
            return java.util.stream.Stream.of(1).onClose(cleanup);
        }
    }

    public interface CachedQueryDao extends UncheckedNonUpdateCrudDao<WuRow, Long, CachedQueryDao> {
        @CacheResult(enabled = true)
        default PreparedQuery getQuery() throws SQLException {
            return prepareQuery("SELECT 1");
        }
    }

    public interface TransactionalQueryDao extends UncheckedNonUpdateCrudDao<WuRow, Long, TransactionalQueryDao> {
        @Transactional
        default PreparedQuery openQuery() throws SQLException {
            return prepareQuery("SELECT 1");
        }
    }

    public interface MandatoryQueryDao extends UncheckedCrudDao<WuRow, Long, MandatoryQueryDao> {
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.SERIALIZABLE)
        default PreparedQuery query(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        @SqlLogEnabled(false)
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.SERIALIZABLE)
        default PreparedQuery loggedQuery(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }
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
