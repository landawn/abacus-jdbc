package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.Cache;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.JoinEntityHelperIntegrationTest;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * Tests for the bounded process-wide DAO proxy pool of {@link DaoImpl}: per-call {@code createDao} with new data sources
 * (or other configuration objects) must not accumulate proxies, while evicted proxies keep working and what their
 * creation registered or allocated is released.
 *
 * <p>Each test runs against an emptied pool with a small capacity and restores the pool's previous entries afterwards,
 * so it neither evicts nor sees the DAOs of other test classes.</p>
 */
class DaoPoolBoundTest extends TestBase {

    public static class PooledEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    interface PooledEntityDao extends CrudDao<PooledEntity, Long, PooledEntityDao> {
    }

    /** A cache that records how often it is closed. */
    public static class RecordingCache implements Jdbc.DaoCache, AutoCloseable {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger closed = new AtomicInteger();

        public RecordingCache(final int capacity, final long evictDelay) {
            created.incrementAndGet();
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return null;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }

    @Cache(impl = RecordingCache.class)
    interface CachedPooledEntityDao extends ReadOnlyCrudDao<PooledEntity, Long, CachedPooledEntityDao> {
    }

    public static final class RacingCache extends RecordingCache {
        private static final CyclicBarrier BOTH_CONSTRUCTED = new CyclicBarrier(2);
        private volatile boolean released;

        public RacingCache(final int capacity, final long evictDelay) throws Exception {
            super(capacity, evictDelay);
            // Each caller must get past the lookup and allocate its own cache before either can publish.
            BOTH_CONSTRUCTED.await(15, TimeUnit.SECONDS);
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return released ? "closed" : "active";
        }

        @Override
        public void close() {
            released = true;
            super.close();
        }
    }

    @Cache(impl = RacingCache.class)
    interface ConcurrentDao extends ReadOnlyCrudDao<PooledEntity, Long, ConcurrentDao> {
        @CacheResult(enabled = true)
        default String findStatus() {
            return "cache miss";
        }
    }

    // Used only by this class, so no other test shares its retained join metadata.
    public interface PooledJoinUserDao extends UncheckedCrudDao<JoinEntityHelperIntegrationTest.JoinUser, Long, PooledJoinUserDao>,
            UncheckedCrudJoinEntityHelper<JoinEntityHelperIntegrationTest.JoinUser, Long, PooledJoinUserDao> {
    }

    @Test
    void concurrentCreationPublishesOneProxyAndClosesOnlyTheDiscardedCache() throws Exception {
        withIsolatedDaoPool(2, () -> {
            final DataSource source = mockDataSource();
            final int createdBefore = RecordingCache.created.get();
            final int closedBefore = RecordingCache.closed.get();
            try (var executor = Executors.newFixedThreadPool(2)) {
                final var first = executor.submit(() -> createDao(ConcurrentDao.class, source));
                final var second = executor.submit(() -> createDao(ConcurrentDao.class, source));
                final ConcurrentDao dao = first.get(30, TimeUnit.SECONDS);

                assertSame(dao, second.get(30, TimeUnit.SECONDS));
                assertSame(dao, createDao(ConcurrentDao.class, source));
                assertEquals(List.of(dao), pooledDaos());
                assertEquals(createdBefore + 2, RecordingCache.created.get());
                assertEquals(closedBefore + 1, RecordingCache.closed.get());
                assertEquals("active", dao.findStatus());
            }
        });
    }

    @Test
    void diagnosticFailureCannotPreventProxyCreation() throws Exception {
        withIsolatedDaoPool(2, () -> {
            final DataSource source = mockDataSource();
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn(PooledEntityDao.class, "Creating Dao proxy", failures,
                    () -> assertSame(source, createDao(PooledEntityDao.class, source).dataSource()));

            assertEquals(1, failures.get());
            assertSame(pooledDaos().getFirst(), createDao(PooledEntityDao.class, source));
        });
    }

    @Test
    void poolIsBoundedAndKeepsRecentlyUsedProxies() throws Exception {
        withIsolatedDaoPool(2, () -> {
            final DataSource ds1 = mockDataSource();
            final DataSource ds2 = mockDataSource();
            final PooledEntityDao dao1 = createDao(PooledEntityDao.class, ds1);
            final PooledEntityDao dao2 = createDao(PooledEntityDao.class, ds2);

            // A repeated call returns the pooled proxy and marks it as recently used.
            assertSame(dao1, createDao(PooledEntityDao.class, ds1));

            // Per-call data sources: the pool stays within its capacity.
            final List<PooledEntityDao> created = new ArrayList<>();

            for (int i = 0; i < 10; i++) {
                created.add(createDao(PooledEntityDao.class, mockDataSource()));
                assertTrue(pooledDaos().size() <= 2, "pool size: " + pooledDaos().size());
            }

            // dao2 was evicted first (dao1 got a second chance). A new call creates a new proxy, while the evicted one keeps working.
            assertFalse(pooledDaos().contains(dao2));
            final PooledEntityDao recreated = createDao(PooledEntityDao.class, ds2);
            assertNotSame(dao2, recreated);
            assertSame(recreated, createDao(PooledEntityDao.class, ds2));
            assertSame(ds2, dao2.dataSource());
            assertSame(PooledEntity.class, dao2.targetEntityClass());
            assertEquals("pooled_entity", dao2.targetTableName());
            assertTrue(created.stream().allMatch(dao -> dao.targetEntityClass() == PooledEntity.class));
        });
    }

    @Test
    void dialectFactoryReusesEqualConfigurationsAndPreservesExplicitDslIdentity() throws Exception {
        withIsolatedDaoPool(10, () -> {
            final DataSource ds = mockDataSource();
            final SqlDialect dialect = PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build();
            final PooledEntityDao custom = JdbcUtil.createDao(PooledEntityDao.class, ds, dialect);
            assertSame(custom, JdbcUtil.createDao(PooledEntityDao.class, ds, dialect.toBuilder().build()));
            assertNotSame(custom, JdbcUtil.createDao(PooledEntityDao.class, ds, dialect.toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build()));

            for (final Dsl dsl : List.of(PSC, Dsl.PAC, Dsl.PLC, Dsl.PSB)) {
                final PooledEntityDao fromOptions = JdbcUtil.createDao(PooledEntityDao.class, ds, JdbcUtil.DaoCreationOptions.builder().dsl(dsl).build());
                assertSame(fromOptions, JdbcUtil.createDao(PooledEntityDao.class, ds, dsl.sqlDialect()));
            }
            assertSame(JdbcUtil.createDao(PooledEntityDao.class, ds), JdbcUtil.createDao(PooledEntityDao.class, ds, PSC.sqlDialect()));

            final Dsl explicit = Dsl.forDialect(dialect);
            final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().dsl(explicit).build();
            final PooledEntityDao fromOptions = JdbcUtil.createDao(PooledEntityDao.class, ds, options);
            assertSame(fromOptions, JdbcUtil.createDao(PooledEntityDao.class, ds, options));
            assertNotSame(custom, fromOptions);
            assertNotSame(fromOptions,
                    JdbcUtil.createDao(PooledEntityDao.class, ds, JdbcUtil.DaoCreationOptions.builder().dsl(Dsl.forDialect(dialect)).build()));
            assertEquals(8, pooledDaos().size());
        });
    }

    @Test
    void parameterHandlerIdentityDoesNotRunApplicationEqualityUnderThePoolLock() throws Exception {
        withIsolatedDaoPool(4, () -> {
            final DataSource ds = mockDataSource();
            final Object queue = staticField(DaoImpl.class, "daoPoolQueue");
            final AtomicInteger namedParameters = new AtomicInteger();
            class Renderer implements java.util.function.BiConsumer<StringBuilder, String> {
                private final int group;

                Renderer(final int group) {
                    this.group = group;
                }

                @Override
                public void accept(final StringBuilder sql, final String name) {
                    namedParameters.incrementAndGet();
                    sql.append(':').append(name);
                }

                @Override
                public boolean equals(final Object other) {
                    assertFalse(Thread.holdsLock(queue), "Publisher called application code after allocating a cache");
                    return other instanceof final Renderer renderer && group == renderer.group;
                }

                @Override
                public int hashCode() {
                    assertFalse(Thread.holdsLock(queue));
                    return 937;
                }
            }

            final SqlDialect first = PSC.sqlDialect().toBuilder().namedParameterHandler(new Renderer(1)).build();
            final SqlDialect second = first.toBuilder().namedParameterHandler(new Renderer(2)).build();
            final SqlDialect equal = first.toBuilder().namedParameterHandler(new Renderer(1)).build();
            final CachedPooledEntityDao dao = JdbcUtil.createDao(CachedPooledEntityDao.class, ds, first);
            assertTrue(namedParameters.get() > 0, "The DAO's named SQL still uses the supplied renderer");
            assertSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, first.toBuilder().build()));
            // Distinct renderers with colliding hashes used to call equals during publication. A throwing
            // callback there left the unpublished DAO's cache open.
            assertNotSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, second));
            assertEquals(first, equal);
            assertNotSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, equal));
            assertEquals(3, pooledDaos().size());
        });
    }

    @Test
    void evictedProxyIsNoLongerResolvedForJoins() throws Exception {
        withIsolatedDaoPool(1, () -> {
            final DataSource ds = mockDataSource();
            final PooledEntityDao dao = createDao(PooledEntityDao.class, ds);
            final PooledEntityDao fallback = createDao(PooledEntityDao.class, mockDataSource()); // evicts dao

            assertFalse(pooledDaos().contains(dao));
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds, fallback));

            // Resolved while pooled, then evicted: the join DAO cache no longer retains (or returns) it.
            final DataSource ds2 = mockDataSource();
            final PooledEntityDao dao2 = createDao(PooledEntityDao.class, ds2); // evicts fallback
            assertSame(dao2, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds2, fallback));
            assertTrue(joinEntityDaoPool().containsValue(dao2));

            createDao(PooledEntityDao.class, mockDataSource()); // evicts dao2

            assertFalse(joinEntityDaoPool().containsValue(dao2));
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds2, fallback));
        });
    }

    @Test
    void cacheCreatedForAnEvictedProxyIsClosedOnlyOnceTheProxyIsUnreachable() throws Exception {
        withIsolatedDaoPool(1, () -> {
            final int closedBefore = RecordingCache.closed.get();
            final int createdBefore = RecordingCache.created.get();
            CachedPooledEntityDao dao = createDao(CachedPooledEntityDao.class, mockDataSource());
            assertEquals(createdBefore + 1, RecordingCache.created.get());

            createDao(PooledEntityDao.class, mockDataSource()); // evicts dao
            assertFalse(pooledDaos().contains(dao));

            // Still in use: its cache must stay open.
            for (int i = 0; i < 3; i++) {
                System.gc();
                Thread.sleep(50);
            }

            assertEquals(closedBefore, RecordingCache.closed.get());
            assertSame(PooledEntity.class, dao.targetEntityClass());

            dao = null; // NOSONAR

            for (int i = 0; i < 200 && RecordingCache.closed.get() == closedBefore; i++) {
                System.gc();
                Thread.sleep(50);
            }

            assertEquals(closedBefore + 1, RecordingCache.closed.get(), "the cache created for an unreachable evicted proxy must be closed");
        });
    }

    @Test
    void cacheOfAPooledProxyIsNotClosed() throws Exception {
        withIsolatedDaoPool(4, () -> {
            final int closedBefore = RecordingCache.closed.get();
            createDao(CachedPooledEntityDao.class, mockDataSource()); // stays pooled although the caller drops it

            for (int i = 0; i < 3; i++) {
                System.gc();
                Thread.sleep(50);
            }

            assertEquals(closedBefore, RecordingCache.closed.get());
        });
    }

    @Test
    void evictedJoinDaoReleasesItsRetainedJoinMetadata() throws Exception {
        withIsolatedDaoPool(2, () -> {
            final PooledJoinUserDao dao1 = JdbcUtil.createDao(PooledJoinUserDao.class, h2DataSource());
            final PooledJoinUserDao dao2 = JdbcUtil.createDao(PooledJoinUserDao.class, h2DataSource());
            final Object key = Tuple.of(PooledJoinUserDao.class, dao1.targetEntityClass(), dao1.targetTableName());

            assertTrue(daoJoinMetadataPool().containsKey(key));

            JdbcUtil.createDao(PooledEntityDao.class, mockDataSource()); // evicts dao1; dao2 still retains the metadata
            assertFalse(pooledDaos().contains(dao1));
            assertTrue(daoJoinMetadataPool().containsKey(key));

            JdbcUtil.createDao(PooledEntityDao.class, mockDataSource()); // evicts dao2
            assertFalse(pooledDaos().contains(dao2));
            assertFalse(daoJoinMetadataPool().containsKey(key), "the last evicted proxy must release the retained join metadata");

            // Both evicted proxies keep their own join metadata.
            assertFalse(JoinInfo.getEntityJoinInfo(dao1.targetDaoInterface(), dao1.targetEntityClass(), dao1.targetTableName()).isEmpty());
            assertEquals(dao2.targetTableName(), dao1.targetTableName());
        });
    }

    @Test
    void failingCapacityWarningCannotStrandAProxyOrSkipJoinMetadataRelease() throws Exception {
        withIsolatedDaoPool(1, () -> {
            final PooledJoinUserDao first = JdbcUtil.createDao(PooledJoinUserDao.class, h2DataSource());
            final Object key = Tuple.of(PooledJoinUserDao.class, first.targetEntityClass(), first.targetTableName());
            final DataSource second = mockDataSource();
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("DAO proxy pool reached", failures, () -> createDao(PooledEntityDao.class, second));

            assertEquals(1, failures.get());
            assertFalse(daoJoinMetadataPool().containsKey(key));
            assertSame(second, ((PooledEntityDao) pooledDaos().getFirst()).dataSource());
            final PooledEntityDao third = createDao(PooledEntityDao.class, mockDataSource());
            assertEquals(List.of(third), pooledDaos());
        });
    }

    private static <T extends DaoBase> T createDao(final Class<T> daoInterface, final DataSource ds) {
        return DaoImpl.createDao(daoInterface, null, ds, PSC, null, null, null);
    }

    /**
     * Runs {@code body} against an empty DAO pool of the given capacity, then restores the pool's previous entries,
     * queue and capacity.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void withIsolatedDaoPool(final int capacity, final Throwables.Runnable<Exception> body) throws Exception {
        final Map pool = (Map) staticField(DaoImpl.class, "daoPool");
        final ArrayDeque queue = (ArrayDeque) staticField(DaoImpl.class, "daoPoolQueue");
        final Map saved;
        final List savedQueue;
        final int previousCapacity;
        final Field warned = DaoImpl.class.getDeclaredField("daoPoolCapacityWarned");
        warned.setAccessible(true);
        final boolean previousWarned;

        synchronized (queue) {
            previousWarned = warned.getBoolean(null);
            warned.setBoolean(null, false);
            saved = new LinkedHashMap(pool);
            savedQueue = new ArrayList(queue);
            pool.clear();
            queue.clear();
            previousCapacity = DaoImpl.setDaoPoolCapacity(capacity);
        }

        try {
            body.run();
        } finally {
            synchronized (queue) {
                pool.clear();
                queue.clear();
                pool.putAll(saved);
                queue.addAll(savedQueue);
                DaoImpl.setDaoPoolCapacity(previousCapacity);
                warned.setBoolean(null, previousWarned);
            }
        }
    }

    private static List<Object> pooledDaos() throws Exception {
        final List<Object> daos = new ArrayList<>();

        for (final Object pooledDao : ((Map<?, ?>) staticField(DaoImpl.class, "daoPool")).values()) {
            final Field daoField = pooledDao.getClass().getDeclaredField("dao");
            daoField.setAccessible(true);
            daos.add(daoField.get(pooledDao));
        }

        return daos;
    }

    private static Map<?, ?> joinEntityDaoPool() throws Exception {
        return (Map<?, ?>) staticField(DaoImpl.class, "joinEntityDaoPool");
    }

    private static Map<?, ?> daoJoinMetadataPool() throws Exception {
        return (Map<?, ?>) staticField(JoinInfo.class, "daoJoinMetadataPool");
    }

    private static Object staticField(final Class<?> cls, final String name) throws Exception {
        final Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static DataSource mockDataSource() {
        return mock(DataSource.class);
    }

    private static DataSource h2DataSource() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_pool_bound_" + System.nanoTime());
        return ds;
    }
}
