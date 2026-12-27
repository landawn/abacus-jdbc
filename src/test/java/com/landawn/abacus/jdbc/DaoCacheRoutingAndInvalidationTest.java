package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Logger;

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
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.SqlTransaction.CreatedBy;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.Tuple.Tuple4;

/**
 * Tests for DAO cache routing by {@link DataSource} identity, invalidation interleavings,
 * fallback refresh keys, join/upsert caching, runtime result shape handling, and pending-commit identity.
 */
class DaoCacheRoutingAndInvalidationTest extends TestBase {

    // ---- Dynamic DataSource routing & namespace GC ----

    private static final ThreadLocal<DataSource> ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Map<DataSource, Integer>> ROUTE_CALLS = ThreadLocal.withInitial(IdentityHashMap::new);

    interface RoutedDao extends ReadOnlyDao<RoutedValue, RoutedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get();
        }

        @RefreshCache
        default void updateValue() {
            // Stands for a write through the current route; the read below counts executions.
        }

        @CacheResult(enabled = true)
        default int findValue() {
            return ROUTE_CALLS.get().merge(dataSource(), 1, Integer::sum);
        }
    }

    public static class RoutedValue {
        public int getId() {
            return 1;
        }

        public void setId(final int id) {
        }
    }

    private record EqualDataSource(Connection connection) implements DataSource {
        @Override
        public boolean equals(final Object obj) {
            return obj instanceof EqualDataSource;
        }

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public Connection getConnection() {
            return connection;
        }

        @Override
        public Connection getConnection(final String username, final String password) {
            return connection;
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(final PrintWriter writer) {
        }

        @Override
        public void setLoginTimeout(final int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(final Class<T> type) throws SQLException {
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(final Class<?> type) {
            return false;
        }
    }

    @Nested
    class DataSourceRouting {
        @ParameterizedTest(name = "thread-local cache={0}")
        @ValueSource(booleans = { false, true })
        void cachedInvocation_routeChanges_keepsResultsSeparateByDataSourceIdentity(final boolean localCache) throws SQLException {
            final DataSource first = equalDataSource();
            final DataSource second = equalDataSource();
            final DataSource constructionSource = equalDataSource();
            final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
            ROUTE.set(first);
            ROUTE_CALLS.get().put(second, 100);

            try {
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, constructionSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
                try (JdbcUtil.DaoCacheScope scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                    assertEquals(1, dao.findValue());
                    assertEquals(1, dao.findValue());
                    ROUTE.set(second);
                    assertEquals(101, dao.findValue(), "The second route must execute rather than reuse the first route's cached value");
                    assertEquals(101, ROUTE_CALLS.get().get(second));
                    ROUTE.set(first);
                    assertEquals(1, dao.findValue());
                    assertEquals(1, ROUTE_CALLS.get().get(first), "The first route must keep its own cached result");
                    ROUTE.set(constructionSource);
                    assertEquals(1, dao.findValue());
                    assertEquals(1, ROUTE_CALLS.get().get(constructionSource), "Routing back to the construction source has its own cache entry");
                    assertEquals(localCache ? 0 : 3, ((Jdbc.DaoCacheByMap) cache).cache().size());
                }
            } finally {
                ROUTE.remove();
                ROUTE_CALLS.remove();
            }
        }

        @ParameterizedTest(name = "thread-local cache={0}")
        @ValueSource(booleans = { false, true })
        void cachedInvocation_manyLiveRoutes_reusesStableNamespaces(final boolean localCache) throws SQLException {
            final DataSource constructionSource = equalDataSource();
            final List<DataSource> routes = new ArrayList<>();
            for (int i = 0; i < 66; i++) {
                final DataSource route = equalDataSource();
                routes.add(route);
                ROUTE_CALLS.get().put(route, i * 100);
            }
            ROUTE.set(routes.get(0));
            final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();

            try {
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, constructionSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
                try (JdbcUtil.DaoCacheScope scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                    for (int pass = 0; pass < 2; pass++) {
                        for (int i = 0; i < routes.size(); i++) {
                            ROUTE.set(routes.get(i));
                            assertEquals(i * 100 + 1, dao.findValue());
                            assertEquals(i * 100 + 1, ROUTE_CALLS.get().get(routes.get(i)), "A live route must retain its original cache entry");
                        }
                    }
                    ROUTE.set(routes.get(0));
                    assertEquals(1, dao.findValue());
                    assertEquals(localCache ? 0 : routes.size(), ((Jdbc.DaoCacheByMap) cache).cache().size(),
                            "Revisiting routes must not accumulate unreachable result-cache entries");
                }
            } finally {
                ROUTE.remove();
                ROUTE_CALLS.remove();
            }
        }

        @ParameterizedTest(name = "thread-local cache={0}")
        @ValueSource(booleans = { false, true })
        void refreshCache_writeOnOneRoute_invalidatesTableResultsOfEveryRoute(final boolean localCache) throws SQLException {
            final DataSource first = equalDataSource();
            final DataSource second = equalDataSource();
            ROUTE_CALLS.get().put(second, 100);
            ROUTE.set(first);

            try {
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, equalDataSource(),
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                try (JdbcUtil.DaoCacheScope scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
                    assertEquals(1, dao.findValue());
                    ROUTE.set(second);
                    assertEquals(101, dao.findValue());
                    dao.updateValue();
                    assertEquals(102, dao.findValue(), "The writing route must not serve its stale cached result");
                    ROUTE.set(first);
                    assertEquals(2, dao.findValue(), "Invalidation is per table, so the other route's cached result is dropped too");
                }
            } finally {
                ROUTE.remove();
                ROUTE_CALLS.remove();
            }
        }

        @Test
        void routedCacheIds_liveSources_keepStableDistinctNamespaces() throws SQLException {
            final DaoImpl.CacheIdentityTokens<DataSource> ids = new DaoImpl.CacheIdentityTokens<>("RoutedDao@1");
            final DataSource first = equalDataSource();
            final DataSource second = equalDataSource();

            final String firstId = ids.get(first);
            assertEquals(firstId, ids.get(first));
            assertNotEquals(firstId, ids.get(second), "Equal but distinct pools need distinct namespaces");
            assertTrue(firstId.startsWith("RoutedDao@1/"), firstId);
            assertEquals(2, ids.size());
        }

        @Test
        void joinMissKeysCompareLiveTargetsByIdentityInBothDirections() throws SQLException {
            final DataSource first = equalDataSource();
            final DataSource second = equalDataSource();
            final var lookup = new DaoImpl.JoinEntityDaoCacheKey(RoutedValue.class, first, false);
            final var miss = lookup.weakCopy();
            assertEquals(lookup, miss);
            assertEquals(miss, lookup);
            assertEquals(miss.hashCode(), lookup.hashCode());
            assertEquals(miss, lookup.weakCopy());
            assertEquals(miss, miss.weakCopy());
            assertTrue(miss.equals(miss));
            assertNotEquals(miss, first);
            final var unbound = new DaoImpl.JoinEntityDaoCacheKey(RoutedValue.class, null, false);
            assertEquals(unbound, unbound.weakCopy());
            assertNotEquals(miss, new DaoImpl.JoinEntityDaoCacheKey(RoutedValue.class, second, false));
            assertNotEquals(miss, new DaoImpl.JoinEntityDaoCacheKey(RoutedValue.class, first, true));
            assertNotEquals(miss, new DaoImpl.JoinEntityDaoCacheKey(RoutedValue.class, null, false));
            Reference.reachabilityFence(lookup);
        }

        @Test
        void joinMissCanReleaseTheEntityLoaderWhileTheDataSourceStaysLive() throws Exception {
            final DataSource live = equalDataSource();
            final List<DaoImpl.JoinEntityDaoCacheKey> misses = new ArrayList<>();
            final WeakReference<ClassLoader> retired = recordJoinMiss(live, misses);

            for (int attempt = 0; attempt < 50 && !retired.refersTo(null); attempt++) {
                System.gc();
                Thread.sleep(20);
            }

            assertTrue(retired.refersTo(null), "A cached miss must not keep a discarded entity class loader reachable");
            assertNotEquals(misses.getFirst(), misses.getLast(), "Cleared weak targets must not compare equal merely because both have become null");
            Reference.reachabilityFence(misses);
            Reference.reachabilityFence(live);
        }

        @Test
        void routedCacheIds_collectedSource_isReleasedAndExpunged() throws Exception {
            final DaoImpl.CacheIdentityTokens<DataSource> ids = new DaoImpl.CacheIdentityTokens<>("RoutedDao@1");
            final DataSource live = equalDataSource();
            final String token = ids.get(live);
            final WeakReference<DataSource> retired = registerTransientSource(ids);

            for (int attempt = 0; attempt < 50 && retired.get() != null; attempt++) {
                System.gc();
                Thread.sleep(20);
            }

            assertNull(retired.get(), "A namespace must not keep a retired data source reachable");
            assertEquals(2, ids.size());

            // A stable pool can keep serving requests long after routing stopped changing. Reads
            // should reclaim stale tokens even when no new pool ever registers.
            for (int attempt = 0; attempt < 50 && ids.size() > 1; attempt++) {
                assertEquals(token, ids.get(live));
                if (ids.size() > 1) {
                    Thread.sleep(20);
                }
            }
            assertEquals(1, ids.size());

            ids.get(equalDataSource());
            assertEquals(2, ids.size());
            assertEquals(ids.get(live), ids.get(live));
        }

        private WeakReference<ClassLoader> recordJoinMiss(final DataSource source, final List<DaoImpl.JoinEntityDaoCacheKey> misses) {
            final ClassLoader loader = new ClassLoader(DaoCacheRoutingAndInvalidationTest.class.getClassLoader()) {
            };
            final Class<?> target = Proxy.newProxyInstance(loader, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null).getClass();
            final var lookup = new DaoImpl.JoinEntityDaoCacheKey(target, source, false);
            misses.add(lookup.weakCopy());
            misses.add(lookup.weakCopy());
            assertEquals(misses.getFirst(), misses.getLast());
            Reference.reachabilityFence(lookup);
            return new WeakReference<>(loader);
        }

        private WeakReference<DataSource> registerTransientSource(final DaoImpl.CacheIdentityTokens<DataSource> ids) throws SQLException {
            final DataSource transientSource = equalDataSource();
            ids.get(transientSource);
            return new WeakReference<>(transientSource);
        }

        private DataSource equalDataSource() throws SQLException {
            final Connection connection = mock(Connection.class);
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(connection.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn("H2");
            when(metadata.getDatabaseProductVersion()).thenReturn("2");
            return new EqualDataSource(connection);
        }
    }

    // ---- Cache invalidation interleavings & nested read policies ----

    private interface InvalidationSource extends DataSource {
        String load(String key);
    }

    @CacheResult(enabled = true, filter = { "" })
    public interface EmptyFilter {
    }

    @CacheResult(enabled = true, filter = "getInherited")
    @RefreshCache(filter = {})
    public interface InvalidationCachedDao extends NonUpdateCrudDao<Record, Long, InvalidationCachedDao>, EmptyFilter {
        default String getInherited(final String key) {
            return ((InvalidationSource) dataSource()).load(key);
        }

        default String getUncached(final String key) {
            return ((InvalidationSource) dataSource()).load(key);
        }

        @CacheResult(enabled = true)
        default String getExplicit() {
            return ((InvalidationSource) dataSource()).load("explicit");
        }

        @CacheResult(enabled = true, cacheNestedResults = false)
        default String getComposite() {
            return getNested();
        }

        @CacheResult(enabled = true, cacheNestedResults = false)
        default String getNested() {
            return getInherited("part") + "/" + getExplicit();
        }

        @RefreshCache
        default void invalidate() {
        }

        @RefreshCache
        default void refresh() {
            ((InvalidationSource) dataSource()).load("refresh");
        }

        default void updateWithoutRefresh() {
        }
    }

    private static final class InterleavedMap extends ConcurrentHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        final AtomicReference<Runnable> beforeNextPut = new AtomicReference<>();

        @Override
        public Object put(final String key, final Object value) {
            final Runnable pending = beforeNextPut.getAndSet(null);
            if (pending != null) {
                pending.run();
            }
            return super.put(key, value);
        }
    }

    @Nested
    class CacheInvalidation {
        private final InvalidationSource source = mock(InvalidationSource.class);

        @ParameterizedTest(name = "custom cache = {0}")
        @ValueSource(booleans = { true, false })
        void writeDuringCachePut_removesTheStaleEntryBeforeTheNextRead(final boolean customCache) {
            final var entries = new InterleavedMap();
            final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(entries);
            final InvalidationCachedDao dao = create(customCache ? mock(Jdbc.DaoCache.class, delegatesTo(cache)) : cache);
            when(source.load("row")).thenReturn("old", "new");
            entries.beforeNextPut.set(dao::invalidate);

            assertEquals("old", dao.getInherited("row"));
            assertTrue(entries.isEmpty(), "The invalidation ran before the stale result reached the map");
            assertEquals("new", dao.getInherited("row"));
            assertFalse(entries.isEmpty());
            assertEquals("new", dao.getInherited("row"));
            verify(source, times(2)).load("row");
        }

        @Test
        void writeDuringRead_preventsStoringAnOutdatedResult() {
            final var entries = new ConcurrentHashMap<String, Object>();
            final InvalidationCachedDao dao = create(Jdbc.DaoCache.createByMap(entries));
            when(source.load("row")).thenAnswer(call -> {
                dao.invalidate();
                return "old";
            }).thenReturn("new");

            assertEquals("old", dao.getInherited("row"));
            assertTrue(entries.isEmpty());
            assertEquals("new", dao.getInherited("row"));
            assertEquals(1, entries.size());
        }

        @Test
        void nestedReads_skipInheritedCachingButRespectExplicitMethodPolicies() {
            final InvalidationCachedDao dao = create(Jdbc.DaoCache.createByMap());
            when(source.load("part")).thenReturn("first", "second", "third");
            when(source.load("explicit")).thenReturn("explicit", "changed");

            assertEquals("first/explicit", dao.getComposite());
            assertEquals("first/explicit", dao.getComposite());
            assertEquals("first/explicit", dao.getNested());
            assertEquals("explicit", dao.getExplicit());
            assertEquals("second", dao.getInherited("part"));
            assertEquals("second", dao.getInherited("part"));
            verify(source, times(2)).load("part");
            verify(source).load("explicit");
        }

        @Test
        void nestedReadFailure_restoresInheritedCachingForTheNextCall() {
            final InvalidationCachedDao dao = create(Jdbc.DaoCache.createByMap());
            final IllegalStateException failure = new IllegalStateException("failed read");
            when(source.load("part")).thenThrow(failure).thenReturn("restored", "stale");
            assertSame(failure, assertThrows(IllegalStateException.class, dao::getComposite));
            assertEquals("restored", dao.getInherited("part"));
            assertEquals("restored", dao.getInherited("part"));
            verify(source, times(2)).load("part");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void failedCommitRegistration_preservesAnEarlierWriteFailure(final boolean writeFails) {
            final InvalidationCachedDao dao = create(Jdbc.DaoCache.createByMap());
            final TransactionContext transaction = mock(TransactionContext.class);
            final IllegalStateException registration = new IllegalStateException("registration failed");
            final IllegalArgumentException write = new IllegalArgumentException("write failed");
            doThrow(registration).when(transaction).addCommitAction(any(), any(Runnable.class));
            if (writeFails) {
                when(source.load("refresh")).thenThrow(write);
            }

            try (var contexts = mockStatic(TransactionContext.class)) {
                contexts.when(() -> TransactionContext.getTransaction(source, CreatedBy.JDBC_UTIL)).thenReturn(transaction);

                final RuntimeException reported = assertThrows(RuntimeException.class, dao::refresh);
                if (writeFails) {
                    assertSame(write, reported);
                    assertEquals(List.of(registration), List.of(reported.getSuppressed()));
                } else {
                    assertSame(registration, reported);
                }
            }
            verify(transaction).addCommitAction(any(), any(Runnable.class));
        }

        @Test
        void emptyMethodFilters_matchNeitherReadsNorWrites() {
            final InvalidationCachedDao dao = create(Jdbc.DaoCache.createByMap());
            when(source.load("row")).thenReturn("first", "second", "third");
            assertEquals("first", dao.getInherited("row"));
            dao.updateWithoutRefresh();
            assertEquals("first", dao.getInherited("row"));
            assertEquals("second", dao.getUncached("row"));
            assertEquals("third", dao.getUncached("row"));
        }

        private InvalidationCachedDao create(final Jdbc.DaoCache cache) {
            return JdbcUtil.createDao(InvalidationCachedDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        }
    }

    // ---- Refresh fallback cache key ----

    @CacheResult(enabled = true)
    public interface FallbackKeyDao extends UncheckedNonUpdateCrudDao<FbRow, Long, FallbackKeyDao> {
        @Query("SELECT name FROM \"fb#cache%tbl\" WHERE id = :id")
        String findCachedName(@Bind("id") long id);

        @RefreshCache
        @Query("INSERT INTO \"fb#cache%tbl\" (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);
    }

    @Table("fb_row")
    public static class FbRow {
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

    @Nested
    class RefreshFallbackCacheKey {
        private static final String TABLE = "\"fb#cache%tbl\"";
        private JdbcDataSource dataSource;
        private Connection keeper;

        @BeforeEach
        void createDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:dao_impl_refresh_fallback_" + System.nanoTime());
            keeper = dataSource.getConnection();

            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE " + TABLE + " (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private void updateBehindTheCache(final String name) throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE " + TABLE + " SET name = '" + name + "' WHERE id = 1");
            }
        }

        @Test
        void writeWithoutSerializableCacheKey_invalidatesTheEncodedTableOutsideAndInsideTransaction() throws SQLException {
            final List<String> refreshKeys = new CopyOnWriteArrayList<>();
            final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
            final Jdbc.DaoCache recordingCache = Mockito.mock(Jdbc.DaoCache.class, Mockito.withSettings().defaultAnswer(inv -> {
                if (inv.getMethod().getName().equals("update")) {
                    refreshKeys.add(inv.getArgument(0));
                }

                return inv.getMethod().invoke(delegate, inv.getArguments());
            }));

            final FallbackKeyDao dao = JdbcUtil.createDao(FallbackKeyDao.class, dataSource,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName(TABLE).cache(recordingCache).build());

            dao.insertRaw(1L, "initial");
            assertEquals("initial", dao.findCachedName(1L));
            updateBehindTheCache("v2");
            assertEquals("initial", dao.findCachedName(1L), "served from the cache");

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(
                        () -> JdbcUtil.createCacheKey(anyString(), argThat(name -> name != null && name.contains("insertRaw")), anyString(), any(), any()))
                        .thenReturn(null);

                refreshKeys.clear();
                dao.insertRaw(2L, "second");

                assertEquals(1, refreshKeys.size(), refreshKeys.toString());
                final String fallbackKey = refreshKeys.get(0);
                final String[] segments = fallbackKey.split(JdbcUtil.CACHE_KEY_SEPARATOR, -1);
                assertEquals(4, segments.length, fallbackKey);
                assertTrue(segments[0].endsWith("insertRaw"), fallbackKey);
                assertEquals(JdbcUtil.encodeCacheKeySegment(TABLE), segments[1], fallbackKey);
                assertEquals("", segments[3], fallbackKey);
                assertEquals("v2", dao.findCachedName(1L), "the fallback key invalidated the encoded table");

                updateBehindTheCache("v3");
                assertEquals("v2", dao.findCachedName(1L), "served from the cache");

                try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSource)) {
                    dao.insertRaw(3L, "third");
                    tran.commit();
                }

                assertEquals("v3", dao.findCachedName(1L), "the fallback key invalidated the encoded table after the commit");
            }

            assertNull(dao.findCachedName(99L));
        }
    }

    // ---- Upsert cache invalidation & snapshot sharing ----

    @Table(name = "upsert_cache_item")
    public static final class UpsertItem {
        @Id
        public long id;
        public String name;
    }

    public interface UpsertItemDao extends CrudDao<UpsertItem, Long, UpsertItemDao> {
    }

    public interface ForwardingUpsertDao extends CrudDao<UpsertItem, Long, ForwardingUpsertDao> {
        @Override
        default UpsertItem upsert(final UpsertItem item, final Condition cond) throws SQLException {
            return CrudDao.super.upsert(item, cond);
        }

        @Override
        default List<UpsertItem> batchUpsert(final Collection<? extends UpsertItem> items, final Collection<String> names, final int batchSize)
                throws SQLException {
            return CrudDao.super.batchUpsert(items, names, batchSize);
        }
    }

    public interface MutatingUpsertDao extends CrudDao<UpsertItem, Long, MutatingUpsertDao> {
        @Override
        default List<UpsertItem> batchUpsert(final Collection<? extends UpsertItem> items, final Collection<String> names, final int batchSize)
                throws SQLException {
            final List<UpsertItem> result = CrudDao.super.batchUpsert(items, names, batchSize);
            items.clear();
            if (names.contains("name")) {
                names.clear();
            }
            return result;
        }
    }

    @Handler(qualifier = "CLEAR_BATCH", filter = "batchUpsert")
    public interface InterceptedUpsertDao extends CrudDao<UpsertItem, Long, InterceptedUpsertDao> {
        Jdbc.Handler<InterceptedUpsertDao> CLEAR_BATCH = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (args.length == 3) {
                ((Collection<?>) args[0]).clear();
                ((Collection<?>) args[1]).clear();
            }
        });
    }

    @Nested
    @Tag("integration")
    class UpsertCache {
        @Test
        void cachedUpsertOverloadsShareOneSnapshotUnlessAnOverrideNeedsMutableRows() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:upsert_snapshot_" + UUID.randomUUID());
            final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
            final Object[] seen = new Object[4];
            Mockito.doAnswer(invocation -> {
                final Tuple3<java.lang.reflect.Method, ?, ?> signature = invocation.getArgument(4);
                if ("batchUpsert".equals(signature._1.getName())) {
                    final Object[] args = invocation.getArgument(3);
                    seen[args.length] = args[0];
                }
                return null;
            }).when(cache).update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());

            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope(cache)) {
                statement.execute("CREATE TABLE upsert_cache_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
                final UpsertItem item = new UpsertItem();
                item.id = 7;
                item.name = "inserted";
                final List<UpsertItem> rows = new ArrayList<>(List.of(item));
                assertEquals(rows, JdbcUtil.createDao(UpsertItemDao.class, source).batchUpsert(rows));
                assertSame(rows, seen[1]);
                assertEquals(rows, seen[2]);
                assertNotSame(rows, seen[2]);
                assertSame(seen[2], seen[3], "Copies at each delegating overload multiply memory use for large batches");

                item.name = "updated";
                final MutatingUpsertDao custom = JdbcUtil.createDao(MutatingUpsertDao.class, source);
                final List<UpsertItem> result = custom.batchUpsert(rows);
                assertEquals(List.of(item), rows);
                assertEquals("updated", result.getFirst().name);
                final List<String> matchByName = new ArrayList<>(List.of("name"));
                custom.batchUpsert(rows, matchByName);
                assertEquals(List.of("name"), matchByName);
                assertEquals(List.of(item), rows);

                JdbcUtil.createDao(InterceptedUpsertDao.class, source).batchUpsert(rows, matchByName);
                assertEquals(List.of(), seen[3], "The inner handler could edit its local list");
                assertEquals(List.of("name"), matchByName);
                assertEquals(List.of(item), rows);
                try (ResultSet stored = statement.executeQuery("SELECT name FROM upsert_cache_item WHERE id = 7")) {
                    assertTrue(stored.next());
                    assertEquals("updated", stored.getString(1));
                }
            }
        }

        @ParameterizedTest
        @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
        void upsertChecksTheDatabaseEvenWhenTheScopeCachedThePreviousRow(final boolean batch, final boolean forwarding) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:upsert_cache_" + UUID.randomUUID());

            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement();
                 var scope = JdbcUtil.openDaoCacheScope()) {
                statement.execute("CREATE TABLE upsert_cache_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
                statement.execute("INSERT INTO upsert_cache_item VALUES (1, 'original')");
                final CrudDao<UpsertItem, Long, ?> dao = forwarding ? JdbcUtil.createDao(ForwardingUpsertDao.class, source)
                        : JdbcUtil.createDao(UpsertItemDao.class, source);
                final Condition condition = batch
                        ? Filters.in("id", List.of(DaoUtil.TypedParameter.of(1L, ParserUtil.getBeanInfo(UpsertItem.class).getPropInfo("id"))))
                        : Filters.eq("id", 1L);
                assertEquals("original", read(dao, condition, batch));
                assertEquals(1, statement.executeUpdate("DELETE FROM upsert_cache_item"));
                assertEquals("original", read(dao, condition, batch), "An external delete leaves the scoped cache intact");

                final UpsertItem item = new UpsertItem();
                item.id = 1;
                item.name = "replacement";
                if (batch) {
                    dao.batchUpsert(List.of(item));
                } else {
                    dao.upsert(item, condition);
                }

                try (ResultSet rows = statement.executeQuery("SELECT name FROM upsert_cache_item WHERE id = 1")) {
                    assertTrue(rows.next(), "The missing row must be inserted");
                    assertEquals("replacement", rows.getString(1));
                }
                assertEquals("replacement", read(dao, condition, batch), "The upsert invalidates the old cache entry");
                statement.executeUpdate("DELETE FROM upsert_cache_item");
                assertEquals("replacement", read(dao, condition, batch), "Ordinary reads use the cache again");
            }
        }

        private String read(final CrudDao<UpsertItem, Long, ?> dao, final Condition condition, final boolean batch) throws SQLException {
            return batch ? dao.list(condition).getFirst().name : dao.findOnlyOne(condition).get().name;
        }
    }

    // ---- Pending commit holder identity ----

    @Table(name = "pending_commits")
    public static final class PendingItem {
        @Id
        public long id;
    }

    public interface PendingItemDao extends NonUpdateCrudDao<PendingItem, Long, PendingItemDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM pending_commits")
        int countItems() throws SQLException;

        @RefreshCache
        @Query("INSERT INTO pending_commits (id) VALUES (?)")
        void addItem(long id) throws SQLException;
    }

    private static final class EqualHolder extends ConnectionHolder {
        EqualHolder(final Connection connection) {
            super(connection, true);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof EqualHolder;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Nested
    @Tag("integration")
    class PendingCommitIdentity {
        @Test
        void aCompletedHolderCannotReleaseAnEqualHoldersPendingCommit() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:pending_commits_" + UUID.randomUUID());
            try (Connection a = source.getConnection();
                 Connection b = source.getConnection();
                 Statement create = a.createStatement()) {
                create.execute("CREATE TABLE pending_commits (id BIGINT PRIMARY KEY)");
                final PendingItemDao dao = JdbcUtil.createDao(PendingItemDao.class, source,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                a.setAutoCommit(false);
                b.setAutoCommit(false);

                final EqualHolder first = new EqualHolder(a);
                final EqualHolder second = new EqualHolder(b);
                try {
                    addItem(dao, first, 1);
                    addItem(dao, second, 2);

                    a.commit();
                    first.clear();
                    assertEquals(1, dao.countItems());

                    b.commit();
                    second.clear();
                    assertEquals(2, dao.countItems(), "The earlier read could see only one committed row and must not populate the cache");
                } finally {
                    first.clear();
                    second.clear();
                }
            }
        }

        private void addItem(final PendingItemDao dao, final ConnectionHolder holder, final long id) throws SQLException {
            TransactionSynchronizationManager.bindResource(dao.dataSource(), holder);
            try {
                dao.addItem(id);
            } finally {
                TransactionSynchronizationManager.unbindResource(dao.dataSource());
            }
        }
    }

    // ---- Runtime procedure & record result caching ----

    private interface RuntimeSource extends DataSource {
        Object load();
    }

    public interface RuntimeResultsDao extends NonUpdateCrudDao<RuntimeRow, Long, RuntimeResultsDao> {
        @CacheResult(serialization = CacheSerialization.JSON)
        default Object getJson() {
            return ((RuntimeSource) dataSource()).load();
        }

        @CacheResult(serialization = CacheSerialization.KRYO)
        default Object getKryo() {
            return ((RuntimeSource) dataSource()).load();
        }
    }

    public static class RuntimeRow {
        @Id
        public Long id;
    }

    private record LabeledRow(List<String> labels) {
        @Override
        public List<String> labels() {
            if (labels.isEmpty()) {
                throw new AssertionError("labels unavailable");
            }
            return labels;
        }
    }

    @Nested
    class RuntimeResultCaching {
        private final RuntimeSource source = mock(RuntimeSource.class);
        private final RuntimeResultsDao dao = JdbcUtil.createDao(RuntimeResultsDao.class, source,
                SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build());

        @ParameterizedTest(name = "result {1} of {0} contains a JDBC handle")
        @CsvSource({ "2, 1", "2, 2", "3, 1", "3, 2", "3, 3" })
        void aHandleInAnyResultSetBypassesCachingWithoutTakingOwnership(final int count, final int position) {
            final SQLXML handle = mock(SQLXML.class);
            final var outputs = new Jdbc.OutParamResult(List.of(), Map.of());
            final var rows = new ArrayList<>(List.of(List.<Object> of(1), List.<Object> of(2), List.<Object> of(3)));
            rows.set(position - 1, List.of(Map.of("payload", Optional.of(handle))));
            final Object procedure = count == 2 ? Tuple.of(rows.get(0), rows.get(1), outputs) : Tuple.of(rows.get(0), rows.get(1), rows.get(2), outputs);
            when(source.load()).thenReturn(procedure, "fresh");

            assertSame(procedure, dao.getJson());
            assertEquals("fresh", dao.getJson());
            verify(source, times(2)).load();
            verifyNoInteractions(handle);
        }

        @Test
        void procedureRowsWithResourceValuedIdsAreNeverCached() {
            final SQLXML handle = mock(SQLXML.class);
            final var scalarId = Seid.of("Row").set("id", 1L);
            final var resourceId = Seid.of("Row").set("id", 2L).set("payload", handle);
            final var procedure = Tuple.of(List.of(scalarId, resourceId), new Jdbc.OutParamResult(List.of(), Map.of()));
            when(source.load()).thenReturn(procedure, "fresh");

            assertSame(procedure, dao.getJson());
            assertEquals("fresh", dao.getJson());
            verify(source, times(2)).load();
            verifyNoInteractions(handle);
        }

        @Test
        void jsonRebuildsUntypedProcedureResultsAndOutputValuesOnEachHit() {
            final byte[] payload = { 1, 2 };
            final Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kathmandu"));
            calendar.setTimeInMillis(123456789);
            final Timestamp stamp = Timestamp.valueOf("2025-01-01 00:00:00.123456789");
            final Dataset table = new RowDataset(List.of("id"), List.of(List.of(17L)));
            final var params = List.of(Jdbc.OutParam.of("payload", Types.VARBINARY), Jdbc.OutParam.of("time", Types.TIMESTAMP));
            final var outputs = new Jdbc.OutParamResult(params, Map.of("payload", payload, "time", calendar));
            final var procedure = Optional.of(Tuple.of(table, List.of(5L), stamp, outputs));
            when(source.load()).thenReturn(procedure);

            assertSame(procedure, dao.getJson());
            payload[0] = 7;
            calendar.clear();
            stamp.setNanos(0);

            for (int i = 0; i < 2; i++) {
                final Optional<?> wrapped = assertInstanceOf(Optional.class, dao.getJson());
                final Tuple4<?, ?, ?, ?> copy = assertInstanceOf(Tuple4.class, wrapped.orElseThrow());
                assertNotSame(table, copy._1);
                assertEquals(17L, (Object) assertInstanceOf(Dataset.class, copy._1).get(0, 0));
                assertEquals(List.of(5L), copy._2);
                final Timestamp copiedStamp = assertInstanceOf(Timestamp.class, copy._3);
                assertEquals(123456789, copiedStamp.getNanos());
                final Jdbc.OutParamResult copiedOutputs = assertInstanceOf(Jdbc.OutParamResult.class, copy._4);
                assertEquals(params, copiedOutputs.getOutParams());
                final byte[] copiedBytes = copiedOutputs.getOutParamValue("payload");
                final Calendar copiedCalendar = copiedOutputs.getOutParamValue("time");
                assertArrayEquals(new byte[] { 1, 2 }, copiedBytes);
                assertEquals(123456789L, copiedCalendar.getTimeInMillis());
                assertEquals("Asia/Kathmandu", copiedCalendar.getTimeZone().getID());

                copiedStamp.setNanos(2);
                copiedBytes[1] = 3;
                copiedCalendar.clear();
            }
            verify(source).load();
        }

        @Test
        void recordAccessorErrorEscapesKryoAndTheSameRecordCanBeRetried() {
            final var labels = new ArrayList<String>();
            final var row = new LabeledRow(labels);
            when(source.load()).thenReturn(row);

            final AssertionError failure = assertThrows(AssertionError.class, dao::getKryo);
            assertEquals("labels unavailable", failure.getMessage());

            labels.add("ready");
            assertSame(row, dao.getKryo());
            labels.clear();
            assertEquals(List.of("ready"), assertInstanceOf(LabeledRow.class, dao.getKryo()).labels());
            verify(source, times(2)).load();
        }
    }

    // ---- Join entity caching & multi-table invalidation ----

    @Table(name = "jc_parent")
    public static class JoinParent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<JoinChild> children;
        @JoinedBy("id=DaoCacheRoutingAndInvalidationTest$JoinLink.parentId, DaoCacheRoutingAndInvalidationTest$JoinLink.childId=id")
        public List<JoinChild> linked;
    }

    public static final class TransientJoinParent extends JoinParent {
        public transient long marker = 1L;
    }

    @Table(name = "jc_child")
    public static final class JoinChild {
        @Id
        public long id;
        public long parentId;
    }

    @Table(name = "jc_link")
    public static final class JoinLink {
        @Id
        public long parentId;
        public long childId;
    }

    public interface JoinParentsDao extends CrudDao<JoinParent, Long, JoinParentsDao>, CrudJoinEntityHelper<JoinParent, Long, JoinParentsDao> {
    }

    public interface UncheckedJoinParentsDao
            extends UncheckedCrudDao<JoinParent, Long, UncheckedJoinParentsDao>, UncheckedCrudJoinEntityHelper<JoinParent, Long, UncheckedJoinParentsDao> {
    }

    @CacheResult(enabled = true, filter = "get.*")
    public interface SharedJoinParentsDao
            extends ReadOnlyCrudDao<JoinParent, Long, SharedJoinParentsDao>, ReadOnlyCrudJoinEntityHelper<JoinParent, Long, SharedJoinParentsDao> {
    }

    @CacheResult(enabled = true, filter = "batchGet")
    public interface SharedBatchReadsDao
            extends ReadOnlyCrudDao<JoinParent, Long, SharedBatchReadsDao>, ReadOnlyCrudJoinEntityHelper<JoinParent, Long, SharedBatchReadsDao> {
    }

    private static final ThreadLocal<Supplier<DataSource>> BATCH_ROUTE = new ThreadLocal<>();

    @CacheResult(enabled = true, filter = "batchGet")
    public interface RoutedBatchReadsDao
            extends ReadOnlyCrudDao<JoinParent, Long, RoutedBatchReadsDao>, ReadOnlyCrudJoinEntityHelper<JoinParent, Long, RoutedBatchReadsDao> {
        @Override
        default DataSource dataSource() {
            return BATCH_ROUTE.get().get();
        }

        @Override
        @CacheResult(enabled = true)
        default JoinParent getOrNull(final Long id, final Collection<String> columns, final Collection<Class<?>> joins) throws SQLException {
            return ReadOnlyCrudJoinEntityHelper.super.getOrNull(id, columns, joins);
        }
    }

    @CacheResult(enabled = true, filter = "get.*")
    public interface ForwardingJoinReadsDao<S extends ForwardingJoinReadsDao<S>>
            extends ReadOnlyCrudDao<JoinParent, Long, S>, ReadOnlyCrudJoinEntityHelper<JoinParent, Long, S> {
        @Override
        @Transactional(propagation = Propagation.SUPPORTS)
        default JoinParent getOrNull(final Long id, final boolean all) throws SQLException {
            return ReadOnlyCrudJoinEntityHelper.super.getOrNull(id, all);
        }

        default JoinParent inspectWithChildren(final Long id) throws SQLException {
            return ReadOnlyCrudJoinEntityHelper.super.getOrNull(id, true);
        }
    }

    public interface InheritedJoinReadsDao extends ForwardingJoinReadsDao<InheritedJoinReadsDao> {
    }

    public interface ExplicitJoinQueryDao
            extends ReadOnlyCrudDao<JoinParent, Long, ExplicitJoinQueryDao>, ReadOnlyCrudJoinEntityHelper<JoinParent, Long, ExplicitJoinQueryDao> {
        @Override
        @Query("SELECT id FROM jc_parent WHERE id = ? AND ?")
        @CacheResult(enabled = true)
        JoinParent getOrNull(Long id, boolean all) throws SQLException;
    }

    private record DeleteExecutor(Executor worker, boolean delete) implements Executor {
        @Override
        public void execute(final Runnable command) {
            worker.execute(command);
        }
    }

    @SuppressWarnings("deprecation")
    public interface ForwardingJoinDeletesDao
            extends CrudDao<JoinParent, Long, ForwardingJoinDeletesDao>, CrudJoinEntityHelper<JoinParent, Long, ForwardingJoinDeletesDao> {
        @Override
        @Transactional(propagation = Propagation.SUPPORTS)
        default int deleteJoinEntities(final JoinParent entity, final Collection<String> names, final Executor executor) throws SQLException {
            if (!CompletableFuture.supplyAsync(((DeleteExecutor) executor)::delete, executor).join()) {
                return 0;
            }
            return CrudJoinEntityHelper.super.deleteJoinEntities(entity, names, executor);
        }
    }

    public interface JoinChildrenDao extends CrudDao<JoinChild, Long, JoinChildrenDao> {
    }

    public interface JoinLinksDao extends CrudDao<JoinLink, Long, JoinLinksDao> {
    }

    private record CheckingExecutor(Executor worker, JoinChildrenDao children, JoinLinksDao links, boolean openScope) implements Executor {
        @Override
        public void execute(final Runnable operation) {
            worker.execute(operation);
        }
    }

    public interface OtherJoinHelpersDao extends CrudDao<JoinParent, Long, OtherJoinHelpersDao>, CrudJoinEntityHelper<JoinParent, Long, OtherJoinHelpersDao> {
        default int runWithOtherDao(final Throwables.Supplier<Integer, SQLException> operation) throws SQLException {
            return operation.get();
        }
    }

    @SuppressWarnings("deprecation")
    public interface DirectJoinHelpersDao
            extends CrudDao<JoinParent, Long, DirectJoinHelpersDao>, CrudJoinEntityHelper<JoinParent, Long, DirectJoinHelpersDao> {
        @Override
        default int deleteJoinEntities(final JoinParent row, final Collection<String> names, final Executor worker) throws SQLException {
            final CheckingExecutor check = (CheckingExecutor) worker;
            try (var scope = check.openScope() ? JdbcUtil.openDaoCacheScope() : null) {
                assertTrue(check.children().get(10L).isPresent());
                assertTrue(check.links().get(1L).isPresent());
                final int deleted = CrudJoinEntityHelper.super.deleteJoinEntities(row, names, worker);
                assertTrue(check.children().get(10L).isEmpty());
                assertTrue(check.links().get(1L).isEmpty());
                return deleted;
            }
        }

        default int deleteChildren(final JoinParent row, final Executor worker) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(row, List.of("children"), worker);
        }

        default int removeChildren(final List<JoinParent> rows, final Executor worker) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(rows, List.of("children"), worker);
        }

        default int removeViaOther(final OtherJoinHelpersDao other, final JoinParent row, final Executor worker) throws SQLException {
            return other.runWithOtherDao(() -> CrudJoinEntityHelper.super.deleteJoinEntities(row, List.of("children"), worker));
        }
    }

    @Table("jc_child")
    public static class JoinNode {
        @Id
        public long id;
        public long parentId;
        @JoinedBy("id=parentId")
        public List<JoinNode> children;
    }

    public interface JoinNodesDao extends CrudDao<JoinNode, Long, JoinNodesDao>, CrudJoinEntityHelper<JoinNode, Long, JoinNodesDao> {
        @SuppressWarnings("deprecation")
        default int deleteChildren(final JoinNode parent, final Executor worker) throws SQLException {
            final int count = CrudJoinEntityHelper.super.deleteJoinEntities(parent, List.of("children"), worker);
            assertTrue(get(10L).isEmpty(), "The child can belong to the same table as its parent");
            return count;
        }
    }

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class JoinCache {
        private final JdbcDataSource source = new JdbcDataSource();
        private Connection keeper;
        private JoinParentsDao parents;
        private UncheckedJoinParentsDao unchecked;
        private JoinChildrenDao children;
        private JoinLinksDao links;

        @BeforeAll
        void createDatabase() throws SQLException {
            source.setURL("jdbc:h2:mem:join_cache_" + UUID.randomUUID());
            keeper = source.getConnection();
            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE jc_parent (id BIGINT PRIMARY KEY)");
                statement.execute("CREATE TABLE jc_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
                statement.execute("CREATE SCHEMA archive");
                statement.execute("CREATE TABLE archive.jc_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
                statement.execute("INSERT INTO archive.jc_child VALUES (10, 2)");
                statement.execute("CREATE TABLE jc_link (parent_id BIGINT PRIMARY KEY, child_id BIGINT REFERENCES jc_child(id) ON DELETE CASCADE)");
                statement.execute("INSERT INTO jc_parent VALUES (1), (2)");
            }
            parents = JdbcUtil.createDao(JoinParentsDao.class, source);
            unchecked = JdbcUtil.createDao(UncheckedJoinParentsDao.class, source);
            children = JdbcUtil.createDao(JoinChildrenDao.class, source);
            links = JdbcUtil.createDao(JoinLinksDao.class, source);
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @BeforeEach
        void seed() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.executeUpdate("DELETE FROM jc_child");
                statement.executeUpdate("INSERT INTO jc_child VALUES (10, 1), (20, 2)");
                statement.executeUpdate("INSERT INTO jc_link VALUES (1, 10), (2, 20)");
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "single", "singleton", "batch", "type", "parallel", "commit", "rollback", "spring" })
        @SuppressWarnings("deprecation")
        void deletingThroughTheParentInvalidatesChildReadsInEveryActiveScope(final String mode) throws SQLException {
            final Map<String, Object> outer = new HashMap<>();
            outer.put("other#unrelated#id#args", 1);
            final boolean rollback = mode.equals("rollback");
            try (var scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(outer))) {
                final JoinParent one = parents.get(1L).get();
                final JoinParent two = parents.get(2L).get();
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")));
                try (var pool = new Jdbc.DefaultDaoCache(16, 0);
                     var nested = JdbcUtil.openDaoCacheScope(pool)) {
                    assertTrue(children.get(10L).isPresent());
                    switch (mode) {
                        case "single" -> assertEquals(1, parents.deleteJoinEntities(one, "children"));
                        case "singleton" -> assertEquals(1, unchecked.deleteJoinEntities(List.of(one), "children"));
                        case "batch" -> assertEquals(2, parents.deleteJoinEntities(List.of(one, two), "children"));
                        case "type" -> assertEquals(1, unchecked.deleteJoinEntities(one, JoinChild.class));
                        case "parallel" -> {
                            try (var workers = Executors.newSingleThreadExecutor()) {
                                assertEquals(1, parents.deleteJoinEntities(one, List.of("children"), workers));
                            }
                        }
                        case "commit", "rollback" -> {
                            try (var transaction = JdbcUtil.beginTransaction(source)) {
                                assertEquals(1, parents.deleteJoinEntities(one, "children"));
                                assertTrue(children.get(10L).isEmpty());
                                assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")), "Eviction waits for commit");
                                if (!rollback) {
                                    transaction.commit();
                                }
                            }
                        }
                        case "spring" -> new TransactionTemplate(new DataSourceTransactionManager(source))
                                .executeWithoutResult(status -> assertEquals(1, unchecked.deleteJoinEntities(one, "children")));
                        default -> throw new AssertionError(mode);
                    }
                    assertEquals(rollback, children.get(10L).isPresent());
                }
                assertEquals(rollback, children.get(10L).isPresent());
                assertEquals(rollback, links.get(1L).isPresent(), "A direct delete can cascade to a known junction too");
                assertEquals(!mode.equals("batch"), children.get(20L).isPresent());
                assertEquals(1, outer.get("other#unrelated#id#args"));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        @SuppressWarnings("deprecation")
        void workerDeleteAfterSpringCompletionStillInvalidatesTheCallingScope(final boolean rollback) throws SQLException {
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Map<String, Object> outer = new HashMap<>();
            try (var cache = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(outer));
                 var workers = Executors.newSingleThreadExecutor()) {
                final JoinParent parent = parents.get(1L).get();
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")));
                new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(final int completion) {
                            try {
                                assertEquals(rollback ? STATUS_ROLLED_BACK : STATUS_COMMITTED, completion);
                                assertEquals(1, rollback ? unchecked.deleteJoinEntities(List.of(parent), List.of("children"), workers)
                                        : parents.deleteJoinEntities(parent, List.of("children"), workers));
                            } catch (final Throwable e) {
                                failure.set(e);
                            }
                        }
                    });
                    if (rollback) {
                        status.setRollbackOnly();
                    }
                });
                assertNull(failure.get());
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
                assertTrue(children.get(20L).isPresent());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        @SuppressWarnings("deprecation")
        void anActiveTransactionRefreshesOnlyTheInlinePropertyDelete(final boolean spring) throws SQLException {
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            final Executor unused = task -> {
                throw new AssertionError("A transactional join DELETE must use the caller's connection");
            };
            final JoinParent parent = parents.get(1L).get();
            try (var cache = JdbcUtil.openDaoCacheScope(custom)) {
                if (spring) {
                    new TransactionTemplate(new DataSourceTransactionManager(source))
                            .executeWithoutResult(status -> assertEquals(1, unchecked.deleteJoinEntities(parent, List.of("children"), unused)));
                } else {
                    try (var transaction = JdbcUtil.beginTransaction(source)) {
                        assertEquals(1, parents.deleteJoinEntities(parent, List.of("children"), unused));
                        transaction.commit();
                    }
                }
            }
            Mockito.verify(custom, Mockito.times(spring ? 2 : 1))
                    .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.eq(1), ArgumentMatchers.any(), ArgumentMatchers.any(),
                            ArgumentMatchers.any());
            Mockito.verify(custom, Mockito.never())
                    .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.any(), ArgumentMatchers.any(),
                            ArgumentMatchers.argThat(args -> args.length == 3), ArgumentMatchers.any());
        }

        @Test
        @SuppressWarnings("deprecation")
        void aFailureAfterSubmissionPreservesTheExecutorArgumentAndInvalidatesTheDeletedRows() throws SQLException {
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            final RejectedExecutionException rejected = new RejectedExecutionException();
            try (var cache = JdbcUtil.openDaoCacheScope();
                 var worker = Executors.newSingleThreadExecutor()) {
                final JoinParent parent = parents.get(1L).get();
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                final Executor executor = task -> {
                    CompletableFuture.runAsync(task, worker).join();
                    throw rejected;
                };
                try (var nested = JdbcUtil.openDaoCacheScope(custom)) {
                    assertSame(rejected,
                            assertThrows(RejectedExecutionException.class, () -> parents.deleteJoinEntities(parent, List.of("children"), executor)));
                }
                Mockito.verify(custom)
                        .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.isNull(), ArgumentMatchers.same(parents),
                                ArgumentMatchers.argThat(args -> args[2] == executor), ArgumentMatchers.any());
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
            }
        }

        @Test
        void invalidationIgnoresCaseButKeepsQualifiedTablesSeparate() throws SQLException {
            final JoinChildrenDao upper = JdbcUtil.createDao(JoinChildrenDao.class, source,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("JC_CHILD").build());
            final JoinChildrenDao archive = JdbcUtil.createDao(JoinChildrenDao.class, source,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("archive.jc_child").build());
            final Map<String, Object> entries = new HashMap<>();
            try (var cache = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries))) {
                assertEquals(2, archive.get(10L).get().parentId);
                assertEquals(1, upper.get(10L).get().parentId);
                final String key = entries.keySet().stream().filter(k -> k.contains("#archive.jc_child#")).findFirst().orElseThrow();
                final Object cached = entries.get(key);
                assertEquals(1, parents.deleteJoinEntities(parents.get(1L).get(), "children"));
                assertTrue(upper.get(10L).isEmpty());
                assertSame(cached, entries.get(key));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void eachTableReceivesTheSameCustomKeySuffixAfterCommit(final boolean transientArgument) throws SQLException {
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            final List<String> keys = new ArrayList<>();
            final JoinParent parent = transientArgument ? new TransientJoinParent() : new JoinParent();
            parent.id = 1L;
            final JoinParentsDao routed = JdbcUtil.createDao(JoinParentsDao.class, source,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("\"parent#%\"").build());
            Mockito.doAnswer(call -> {
                keys.add(call.getArgument(0));
                return null;
            })
                    .when(custom)
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.eq(1), ArgumentMatchers.same(routed),
                            ArgumentMatchers.eq(new Object[] { parent, "children" }), ArgumentMatchers.notNull());

            try (var scope = JdbcUtil.openDaoCacheScope(custom);
                 var transaction = JdbcUtil.beginTransaction(source)) {
                assertEquals(1, routed.deleteJoinEntities(parent, "children"));
                assertTrue(keys.isEmpty());
                transaction.commit();
            }
            assertEquals(3, keys.size());
            final String parentKey = keys.getFirst();
            assertTrue(parentKey.contains("#\"parent%23%25\"#"), parentKey);
            assertEquals(transientArgument, parentKey.endsWith("#"), parentKey);
            assertTrue(keys.contains(parentKey.replace("#\"parent%23%25\"#", "#jc_child#")));
            assertTrue(keys.contains(parentKey.replace("#\"parent%23%25\"#", "#jc_link#")));
        }

        @Test
        void failingCacheCannotPreventInvalidationOfOtherTablesOrScopes() throws SQLException {
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            final IllegalStateException failure = new IllegalStateException("source cache failed");
            Mockito.doThrow(failure)
                    .when(custom)
                    .update(ArgumentMatchers.contains("#jc_parent#"), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                            ArgumentMatchers.any());
            try (var outer = JdbcUtil.openDaoCacheScope()) {
                final JoinParent parent = parents.get(1L).get();
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                    assertSame(failure, assertThrows(IllegalStateException.class, () -> parents.deleteJoinEntities(parent, "children")));
                }
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
            }
            Mockito.verify(custom)
                    .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.eq(1), ArgumentMatchers.same(parents), ArgumentMatchers.any(),
                            ArgumentMatchers.any());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void junctionDeleteAlsoEvictsLinksRemovedByCascade(final boolean batch) throws SQLException {
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertTrue(links.get(1L).isPresent());
                assertTrue(children.get(10L).isPresent());
                final JoinParent one = parents.get(1L).get();
                if (batch) {
                    assertEquals(2, unchecked.deleteJoinEntities(List.of(one, parents.get(2L).get()), "linked"));
                } else {
                    assertEquals(1, parents.deleteJoinEntities(one, "linked"));
                }
                assertTrue(links.get(1L).isEmpty());
                assertTrue(children.get(10L).isEmpty());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "get", "getOrNull", "batchGet", "list", "first", "only" })
        void aChildWriteCannotLeaveAnOldJoinedResultUnderTheParentKey(final String method) throws SQLException {
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals(1, joined(method).children.size());
                assertEquals(1, children.deleteById(10L));
                assertTrue(joined(method).children.isEmpty());
            }
        }

        private JoinParent joined(final String method) throws SQLException {
            return switch (method) {
                case "get" -> parents.get(1L, true).get();
                case "getOrNull" -> unchecked.getOrNull(1L, JoinChild.class);
                case "batchGet" -> parents.batchGet(List.of(1L), null, true, 1).getFirst();
                case "list" -> parents.list(null, true, Filters.eq("id", 1L)).getFirst();
                case "first" -> unchecked.findFirst(null, true, Filters.eq("id", 1L)).get();
                case "only" -> parents.findOnlyOne(null, List.of(JoinChild.class), Filters.eq("id", 1L)).get();
                default -> throw new AssertionError(method);
            };
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        @SuppressWarnings("deprecation")
        void forwardingDefaultsInvalidateTheCallerOnlyWhenTheySubmitJoinDeletes(final boolean delete) throws SQLException {
            final ForwardingJoinDeletesDao dao = JdbcUtil.createDao(ForwardingJoinDeletesDao.class, source);
            final Map<String, Object> entries = new HashMap<>();
            try (var scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries));
                 var pool = Executors.newSingleThreadExecutor()) {
                final JoinParent parent = dao.getOrNull(1L);
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                final String childKey = entries.keySet().stream().filter(key -> key.contains("#jc_child#")).findFirst().orElseThrow();
                final String linkKey = entries.keySet().stream().filter(key -> key.contains("#jc_link#")).findFirst().orElseThrow();
                assertEquals(delete ? 1 : 0, dao.deleteJoinEntities(parent, List.of("children"), new DeleteExecutor(pool, delete)));
                assertEquals(!delete, entries.containsKey(childKey));
                assertEquals(!delete, entries.containsKey(linkKey));
                assertEquals(delete, children.get(10L).isEmpty());
                assertEquals(delete, links.get(1L).isEmpty());
            }
        }

        @ParameterizedTest
        @CsvSource({ "true,false", "true,true", "false,true", "false,false" })
        void workerResultsAreVisibleBeforeTheForwardingDefaultReturns(final boolean outer, final boolean inner) throws SQLException {
            final DirectJoinHelpersDao dao = JdbcUtil.createDao(DirectJoinHelpersDao.class, source);
            try (var scope = outer ? JdbcUtil.openDaoCacheScope() : null;
                 var pool = Executors.newSingleThreadExecutor()) {
                final JoinParent row = dao.getOrNull(1L);
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                assertEquals(1, dao.deleteJoinEntities(row, List.of("children"), new CheckingExecutor(pool, children, links, inner)));
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "single", "batch", "nested" })
        void customNamedDefaultsCanDelegateDirectlyToTheExecutorHelper(final String mode) throws SQLException {
            final DirectJoinHelpersDao dao = JdbcUtil.createDao(DirectJoinHelpersDao.class, source);
            try (var scope = JdbcUtil.openDaoCacheScope();
                 var pool = Executors.newSingleThreadExecutor()) {
                final JoinParent row = dao.getOrNull(1L);
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                assertEquals(1, switch (mode) {
                    case "single" -> dao.deleteChildren(row, pool);
                    case "batch" -> dao.removeChildren(List.of(row), pool);
                    default -> dao.removeViaOther(JdbcUtil.createDao(OtherJoinHelpersDao.class, source), row, pool);
                });
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
            }
        }

        @Test
        void aSelfJoinWorkerAlsoInvalidatesTheSourceBeforeTheDefaultResumes() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.executeUpdate("UPDATE jc_child SET parent_id = 20 WHERE id = 10");
            }
            final JoinNodesDao nodes = JdbcUtil.createDao(JoinNodesDao.class, source);
            try (var scope = JdbcUtil.openDaoCacheScope();
                 var pool = Executors.newSingleThreadExecutor()) {
                assertTrue(nodes.get(10L).isPresent());
                assertEquals(1, nodes.deleteChildren(nodes.getOrNull(20L), pool));
            }
        }

        @Test
        void deletingASelfJoinRefreshesEachCacheOnlyOnceForTheSharedTable() throws SQLException {
            final JoinNodesDao nodes = JdbcUtil.createDao(JoinNodesDao.class, source);
            final JoinNode parent = new JoinNode();
            parent.id = 1L;
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertTrue(nodes.get(10L).isPresent());
                try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                    assertEquals(1, nodes.deleteJoinEntities(parent, "children"));
                }
                assertTrue(nodes.get(10L).isEmpty());
                assertTrue(nodes.get(20L).isPresent());
            }
            Mockito.verify(custom)
                    .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.eq(1), ArgumentMatchers.same(nodes), ArgumentMatchers.any(),
                            ArgumentMatchers.any());
        }

        @Test
        @SuppressWarnings("deprecation")
        void workerCompletionUsesTheSubmittedPropertyIfAnExecutorEditsTheSelection() throws SQLException {
            final List<String> selected = new ArrayList<>(List.of("children"));
            try (var scope = JdbcUtil.openDaoCacheScope();
                 var pool = Executors.newSingleThreadExecutor()) {
                final JoinParent row = parents.getOrNull(1L);
                assertTrue(children.get(10L).isPresent());
                assertEquals(1, parents.deleteJoinEntities(row, selected, task -> {
                    CompletableFuture.runAsync(task, pool).join();
                    selected.set(0, "changedAfterSubmission");
                }));
                assertTrue(children.get(10L).isEmpty());
            }
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void forwardingDefaultPreservesCacheAndSubmissionFailuresAfterWorkerCommit(final boolean reject, final boolean fatal) throws SQLException {
            final DirectJoinHelpersDao dao = JdbcUtil.createDao(DirectJoinHelpersDao.class, source);
            final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
            final RejectedExecutionException rejected = new RejectedExecutionException();
            final Throwable cacheFailure = fatal ? new StackOverflowError("recursive cache update") : new IllegalStateException("update failed");
            final Integer count = reject ? null : 1;
            Mockito.doThrow(cacheFailure)
                    .when(custom)
                    .update(ArgumentMatchers.contains("#jc_child#"), ArgumentMatchers.eq(count), ArgumentMatchers.same(dao), ArgumentMatchers.any(),
                            ArgumentMatchers.any());

            try (var scope = JdbcUtil.openDaoCacheScope();
                 var pool = Executors.newSingleThreadExecutor()) {
                final JoinParent row = dao.getOrNull(1L);
                assertTrue(children.get(10L).isPresent());
                assertTrue(links.get(1L).isPresent());
                final Executor worker = task -> {
                    CompletableFuture.runAsync(task, pool).join();
                    if (reject) {
                        throw rejected;
                    }
                };
                final Throwable primary = reject && !fatal ? rejected : cacheFailure;
                try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                    assertSame(primary, assertThrows(primary.getClass(), () -> dao.deleteChildren(row, worker)));
                }
                if (reject) {
                    assertTrue(List.of(primary.getSuppressed()).contains(fatal ? rejected : cacheFailure));
                }
                assertTrue(children.get(10L).isEmpty());
                assertTrue(links.get(1L).isEmpty());
                Mockito.verify(custom)
                        .update(ArgumentMatchers.contains("#jc_link#"), ArgumentMatchers.eq(count), ArgumentMatchers.same(dao),
                                ArgumentMatchers.argThat(args -> args[1] == worker), ArgumentMatchers.any());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void directCallsFromCustomNamedHelpersNeverFillCachedParents(final boolean scoped) throws SQLException {
            final InheritedJoinReadsDao dao = JdbcUtil.createDao(InheritedJoinReadsDao.class, source,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            try (var scope = scoped ? JdbcUtil.openDaoCacheScope() : null) {
                final JoinParent plain = dao.getOrNull(1L);
                final JoinParent joined = dao.inspectWithChildren(1L);
                assertNotSame(plain, joined);
                assertNull(plain.children);
                assertEquals(1, joined.children.size());
                assertEquals(1, children.deleteById(10L));
                assertTrue(dao.inspectWithChildren(1L).children.isEmpty());
                assertSame(plain, dao.getOrNull(1L));
            }
        }

        @Test
        void aQueryWithTheSignatureOfAJoinMethodUsesItsOwnCachingPolicy() throws SQLException {
            final ExplicitJoinQueryDao dao = JdbcUtil.createDao(ExplicitJoinQueryDao.class, source,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final JoinParent first = dao.getOrNull(1L, true);
            assertEquals(1L, first.id);
            assertNull(first.children);
            assertSame(first, dao.getOrNull(1L, true));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void theCacheGuardAndTheParentReadUseTheSameJoinSelection(final boolean forwarding) throws SQLException {
            final var options = JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build();
            BATCH_ROUTE.set(() -> source);
            try {
                final ReadOnlyCrudJoinEntityHelper<JoinParent, Long, ?> dao;
                final List<Class<?>> joins;
                if (forwarding) {
                    dao = JdbcUtil.createDao(RoutedBatchReadsDao.class, source, options);
                    joins = new ArrayList<>();
                    BATCH_ROUTE.set(() -> {
                        BATCH_ROUTE.set(() -> source);
                        joins.add(JoinChild.class);
                        return source;
                    });
                } else {
                    dao = JdbcUtil.createDao(SharedJoinParentsDao.class, source, options);
                    joins = new ArrayList<>() {
                        @Override
                        public boolean isEmpty() {
                            final boolean empty = super.isEmpty();
                            if (empty) {
                                add(JoinChild.class);
                            }
                            return empty;
                        }
                    };
                }

                final JoinParent plain = dao.getOrNull(1L, null, joins);
                assertEquals(List.of(JoinChild.class), joins);
                assertNull(plain.children, "A cacheable parent read must not acquire associations during routing");
                assertEquals(1, dao.getOrNull(1L, null, joins).children.size());
                assertEquals(1, children.deleteById(10L));
                assertTrue(dao.getOrNull(1L, null, joins).children.isEmpty());
            } finally {
                BATCH_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @CsvSource({ "get,false", "get,true", "getOrNull,false", "getOrNull,true", "joins,false", "joins,true" })
        void customCacheLookupCannotReplaceAnIdOrEnableJoinsAfterTheGuard(final String operation, final boolean scoped) throws SQLException {
            final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
            final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class, AdditionalAnswers.delegatesTo(delegate));
            final boolean joins = operation.equals("joins");
            final List<Object> seen = new ArrayList<>();
            Mockito.doAnswer(invocation -> {
                final Object[] args = invocation.getArgument(2);
                final Object hit = delegate.get(invocation.getArgument(0), invocation.getArgument(1), args, invocation.getArgument(3));
                final int index = joins ? 2 : 0;
                seen.add(args[index]);
                args[index] = joins ? List.of(JoinChild.class) : 2L;
                return hit;
            })
                    .when(cache)
                    .get(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.argThat(args -> args.length == (joins ? 3 : 1)),
                            ArgumentMatchers.argThat(signature -> signature._1.getName().equals(joins ? "getOrNull" : operation)));

            final SharedJoinParentsDao dao = JdbcUtil.createDao(SharedJoinParentsDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            final Throwables.Supplier<JoinParent, SQLException> read = switch (operation) {
                case "get" -> () -> dao.get(1L).get();
                case "getOrNull" -> () -> dao.getOrNull(1L);
                case "joins" -> () -> dao.getOrNull(1L, null, List.of());
                default -> throw new AssertionError(operation);
            };
            try (var scope = scoped ? JdbcUtil.openDaoCacheScope(cache) : null) {
                final JoinParent parent = read.get();
                assertEquals(1L, parent.id);
                assertNull(parent.children);
                assertSame(parent, read.get(), "The entry under the original key must match the requested read");
                assertEquals(joins ? List.of(List.of(), List.of()) : List.of(1L, 1L), seen);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sharedCacheMissCannotChangeTheIdsUsedByTheNestedParentRead(final boolean replaceArgument) throws SQLException {
            final List<Long> ids = new ArrayList<>(List.of(1L));
            final List<String> lookups = new ArrayList<>();
            final Map<String, Object> entries = new HashMap<>();
            final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
            Mockito.doAnswer(invocation -> {
                final String key = invocation.getArgument(0);
                lookups.add(key);
                if (lookups.size() == 1) {
                    if (replaceArgument) {
                        final Object[] args = invocation.getArgument(2);
                        args[0] = List.of(2L);
                    } else {
                        ids.set(0, 2L);
                    }
                }
                return entries.get(key);
            })
                    .when(cache)
                    .get(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.argThat(args -> args.length == 4), ArgumentMatchers.any());
            Mockito.doAnswer(invocation -> {
                final Object[] args = invocation.getArgument(5);
                assertEquals(List.of(1L), args[0]);
                entries.put(invocation.getArgument(0), invocation.getArgument(1));
                return true;
            })
                    .when(cache)
                    .put(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), ArgumentMatchers.any(),
                            ArgumentMatchers.argThat(args -> args.length == 4), ArgumentMatchers.any());

            final SharedBatchReadsDao dao = JdbcUtil.createDao(SharedBatchReadsDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            final List<JoinParent> result = dao.batchGet(ids, null, false, 1);
            assertEquals(List.of(replaceArgument ? 1L : 2L), ids);
            assertEquals(1L, result.getFirst().id);
            final String key = lookups.getFirst();
            assertSame(result, entries.get(key));
            assertSame(result, dao.batchGet(new ArrayList<>(List.of(1L)), null, false, 1));
            assertEquals(List.of(key, key), lookups);
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void customReadCacheUsesTheRequestedIdsAfterRouting(final boolean scoped, final boolean hit) throws SQLException {
            final List<Long> ids = new ArrayList<>(List.of(1L));
            final Map<List<?>, Object> entries = new HashMap<>();
            final List<JoinParent> cached = List.of(parents.getOrNull(1L));
            if (hit) {
                entries.put(List.of(1L), cached);
                entries.put(List.of(2L), List.of(parents.getOrNull(2L)));
            }

            final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
            final List<List<?>> lookups = new ArrayList<>();
            Mockito.doAnswer(invocation -> {
                final Object[] args = invocation.getArgument(2);
                final List<?> key = List.copyOf((Collection<?>) args[0]);
                lookups.add(key);
                return entries.get(key);
            })
                    .when(cache)
                    .get(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.argThat(args -> args.length == 4), ArgumentMatchers.any());
            final Answer<Boolean> put = invocation -> {
                final Object[] args = invocation.getArgument(invocation.getArguments().length - 2);
                entries.put(List.copyOf((Collection<?>) args[0]), invocation.getArgument(1));
                return true;
            };
            Mockito.doAnswer(put)
                    .when(cache)
                    .put(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.argThat(args -> args.length == 4),
                            ArgumentMatchers.any());
            Mockito.doAnswer(put)
                    .when(cache)
                    .put(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), ArgumentMatchers.any(),
                            ArgumentMatchers.argThat(args -> args.length == 4), ArgumentMatchers.any());

            BATCH_ROUTE.set(() -> source);
            try {
                final RoutedBatchReadsDao dao = JdbcUtil.createDao(RoutedBatchReadsDao.class, source,
                        JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
                BATCH_ROUTE.set(() -> {
                    ids.set(0, 2L);
                    return source;
                });
                try (var scope = scoped ? JdbcUtil.openDaoCacheScope(cache) : null) {
                    final List<JoinParent> result = dao.batchGet(ids, null, false, 1);
                    assertEquals(List.of(2L), ids);
                    assertEquals(List.of(List.of(1L)), lookups);
                    assertEquals(1L, result.getFirst().id);
                    if (hit) {
                        assertSame(cached, result);
                    } else {
                        assertSame(result, entries.get(List.of(1L)));
                        assertEquals(1, entries.size());
                    }
                    assertSame(result, dao.batchGet(List.of(1L), null, false, 1));
                    assertEquals(List.of(List.of(1L), List.of(1L)), lookups);
                }
            } finally {
                BATCH_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
        void loadingAssociationsDoesNotMutateAnInstanceSharedByOrdinaryReads(final boolean scoped, final boolean forwarding) throws SQLException {
            if (forwarding) {
                verifyIndependentParents(InheritedJoinReadsDao.class, scoped);
            } else {
                verifyIndependentParents(SharedJoinParentsDao.class, scoped);
            }
        }

        private <D extends ReadOnlyCrudDao<JoinParent, Long, D> & ReadOnlyCrudJoinEntityHelper<JoinParent, Long, D>> void verifyIndependentParents(
                final Class<D> daoClass, final boolean scoped) throws SQLException {
            final D shared = JdbcUtil.createDao(daoClass, source, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final ReadOnlyCrudJoinEntityHelper<JoinParent, Long, D> joins = shared;
            try (var scope = scoped ? JdbcUtil.openDaoCacheScope() : null) {
                final JoinParent plain = shared.getOrNull(1L);
                final JoinParent withChildren = joins.getOrNull(1L, true);
                assertEquals(1, withChildren.children.size());
                assertNotSame(plain, withChildren);
                assertNull(plain.children);
                assertEquals(1, children.deleteById(10L));
                assertTrue(joins.getOrNull(1L, true).children.isEmpty());
                assertSame(plain, joins.getOrNull(1L, false));
            }
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class KeyGenerationRoutingAndInvalidationEdgeCases {

        @Table("edge_m2m_parent")
        public static class M2mParent {
            @Id
            public long id;
            public String name;
            @JoinedBy({ "id=DaoCacheRoutingAndInvalidationTest$KeyGenerationRoutingAndInvalidationEdgeCases$M2mLink.parentId",
                    "DaoCacheRoutingAndInvalidationTest$KeyGenerationRoutingAndInvalidationEdgeCases$M2mLink.childId=id" })
            public List<M2mChild> children;
            @JoinedBy("id=parentId")
            public List<M2mOther> others;
        }

        @Table("edge_m2m_link")
        public static class M2mLink {
            public long parentId;
            public long childId;
        }

        @Table("edge_m2m_child")
        public static class M2mChild {
            @Id
            public long id;
            public String label;
        }

        @Table("edge_m2m_other")
        public static class M2mOther {
            @Id
            public long id;
            public long parentId;
        }

        public interface M2mChildDao extends com.landawn.abacus.jdbc.dao.CrudDao<M2mChild, Long, M2mChildDao> {
        }

        public interface M2mLinkDao extends com.landawn.abacus.jdbc.dao.Dao<M2mLink, M2mLinkDao> {
        }

        public interface M2mOtherDao extends com.landawn.abacus.jdbc.dao.CrudDao<M2mOther, Long, M2mOtherDao> {
        }

        public interface M2mParentDao extends com.landawn.abacus.jdbc.dao.CrudDao<M2mParent, Long, M2mParentDao>,
                com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper<M2mParent, Long, M2mParentDao> {
        }

        private static final ThreadLocal<DataSource> EDGE_ROUTE = new ThreadLocal<>();

        public interface RoutedEdgeDao extends com.landawn.abacus.jdbc.dao.CrudDao<M2mChild, Long, RoutedEdgeDao> {
            @Override
            default DataSource dataSource() {
                return EDGE_ROUTE.get();
            }

            @com.landawn.abacus.jdbc.annotation.Query(value = "INSERT INTO edge_m2m_child ({cols}) VALUES (?, ?)", batch = true)
            void batchInsertWithFragmentArray(@com.landawn.abacus.jdbc.annotation.SqlFragmentList("cols") String[] cols, List<Object[]> rows)
                    throws SQLException;

            @com.landawn.abacus.jdbc.annotation.Query("SELECT label FROM edge_m2m_child WHERE id IN ({ids})")
            List<String> findLabelsByIdArray(@com.landawn.abacus.jdbc.annotation.BindList("ids") Long[] ids) throws SQLException;
        }

        @com.landawn.abacus.jdbc.annotation.RefreshCache(filter = { "batchInsert", "failingWrite" })
        public interface CustomCacheEdgeDao extends com.landawn.abacus.jdbc.dao.NonUpdateCrudDao<M2mChild, Long, CustomCacheEdgeDao> {
            @CacheResult(enabled = true)
            default String zeroArgCached() {
                return "zero";
            }

            default void failingWrite(final RuntimeException failure) {
                throw failure;
            }
        }

        @Test
        void joinEntityDaoCacheKey_andCacheGenerations_andCacheUpdateKey_coverAllEqualityAndResetBranches() throws Exception {
            final DataSource ds1 = mock(DataSource.class);
            final DataSource ds2 = mock(DataSource.class);

            final DaoImpl.JoinEntityDaoCacheKey k1 = new DaoImpl.JoinEntityDaoCacheKey(M2mChild.class, ds1, false);
            final DaoImpl.JoinEntityDaoCacheKey k1Same = new DaoImpl.JoinEntityDaoCacheKey(M2mChild.class, ds1, false);
            final DaoImpl.JoinEntityDaoCacheKey k1Weak = k1.weakCopy();
            final DaoImpl.JoinEntityDaoCacheKey k1Delete = new DaoImpl.JoinEntityDaoCacheKey(M2mChild.class, ds1, true);
            final DaoImpl.JoinEntityDaoCacheKey k2Class = new DaoImpl.JoinEntityDaoCacheKey(M2mOther.class, ds1, false);
            final DaoImpl.JoinEntityDaoCacheKey k2Ds = new DaoImpl.JoinEntityDaoCacheKey(M2mChild.class, ds2, false);
            final DaoImpl.JoinEntityDaoCacheKey kNullDs = new DaoImpl.JoinEntityDaoCacheKey(M2mChild.class, null, false);
            final DaoImpl.JoinEntityDaoCacheKey kNullDsWeak = kNullDs.weakCopy();

            assertEquals(k1, k1);
            assertEquals(k1, k1Same);
            assertEquals(k1.hashCode(), k1Same.hashCode());
            assertEquals(k1, k1Weak);
            assertEquals(k1Weak, k1);
            assertEquals(k1Weak, k1Weak.weakCopy());
            assertNotEquals(k1, "not-a-key");
            assertNotEquals(k1, k1Delete);
            assertNotEquals(k1, k2Class);
            assertNotEquals(k1, k2Ds);
            assertNotEquals(kNullDs, k1);
            assertEquals(kNullDs, kNullDsWeak);

            // Clearing the WeakTarget inside k1Weak keeps the same hash & forDelete while sameTarget returns false
            final java.lang.reflect.Field dsField = DaoImpl.JoinEntityDaoCacheKey.class.getDeclaredField("dataSource");
            dsField.setAccessible(true);
            ((WeakReference<?>) dsField.get(k1Weak)).clear();
            assertNotEquals(k1, k1Weak);
            assertNotEquals(k1Weak, k1);

            final java.lang.reflect.Field entityField = DaoImpl.JoinEntityDaoCacheKey.class.getDeclaredField("entityClass");
            entityField.setAccessible(true);
            ((WeakReference<?>) entityField.get(k1Weak)).clear();
            assertNotEquals(k1, k1Weak);

            // CacheGenerations null tableName & empty invalidation (L6449, L6482-6483)
            assertEquals(0, DaoImpl.CacheGenerations.hashIgnoreCase(null));
            final int slot = DaoImpl.CacheGenerations.slotOf("edge_table");
            final long before = DaoImpl.CacheGenerations.current(slot);
            DaoImpl.CacheGenerations.invalidating("");
            assertTrue(DaoImpl.CacheGenerations.current(slot) > before);

            // CacheUpdateKey equality (L6498)
            final Jdbc.DaoCache c1 = Jdbc.DaoCache.createByMap();
            final Jdbc.DaoCache c2 = Jdbc.DaoCache.createByMap();
            final DaoImpl.CacheUpdateKey uk1 = new DaoImpl.CacheUpdateKey(c1, "Users");
            final DaoImpl.CacheUpdateKey uk1Lower = new DaoImpl.CacheUpdateKey(c1, "users");
            final DaoImpl.CacheUpdateKey ukOtherTable = new DaoImpl.CacheUpdateKey(c1, "orders");
            final DaoImpl.CacheUpdateKey ukOtherCache = new DaoImpl.CacheUpdateKey(c2, "Users");
            assertEquals(uk1, uk1Lower);
            assertEquals(uk1.hashCode(), uk1Lower.hashCode());
            assertNotEquals(uk1, "other");
            assertNotEquals(uk1, ukOtherTable);
            assertNotEquals(uk1, ukOtherCache);
        }

        @Test
        @Tag("integration")
        void routedArraySnapshotsForwardingLargeResultAndJoinDeleteTables() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:routing_edge_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE edge_m2m_child (id BIGINT PRIMARY KEY, label VARCHAR(64))");
                st.execute("CREATE TABLE edge_m2m_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                st.execute("CREATE TABLE edge_m2m_link (parent_id BIGINT, child_id BIGINT)");
                st.execute("CREATE TABLE edge_m2m_other (id BIGINT PRIMARY KEY, parent_id BIGINT)");
            }

            EDGE_ROUTE.set(ds);
            try {
                final RoutedEdgeDao dao = JdbcUtil.createDao(RoutedEdgeDao.class, ds);
                dao.batchInsertWithFragmentArray(new String[] { "id", "label" }, List.of(new Object[] { 1L, "one" }, new Object[] { 2L, "two" }));
                assertEquals(List.of("one", "two"), dao.findLabelsByIdArray(new Long[] { 1L, 2L }));
                assertEquals(List.of(), dao.findLabelsByIdArray(null));

                try (PreparedQuery pq = dao.prepareQueryForLargeResult(List.of("label"), com.landawn.abacus.query.Filters.eq("id", 1L))) {
                    assertEquals(List.of("one"), pq.list(String.class));
                }
                try (NamedQuery nq = dao.prepareNamedQueryForLargeResult(List.of("label"), com.landawn.abacus.query.Filters.eq("id", 2L))) {
                    assertEquals(List.of("two"), nq.list(String.class));
                }
            } finally {
                EDGE_ROUTE.remove();
            }

            // addJoinDeleteTables (L6159-6166)
            final M2mChildDao childDao = JdbcUtil.createDao(M2mChildDao.class, ds);
            final M2mLinkDao linkDao = JdbcUtil.createDao(M2mLinkDao.class, ds);
            final M2mOtherDao otherDao = JdbcUtil.createDao(M2mOtherDao.class, ds);
            final M2mParentDao parentDao = JdbcUtil.createDao(M2mParentDao.class, ds);
            org.junit.jupiter.api.Assertions.assertNotNull(childDao);
            org.junit.jupiter.api.Assertions.assertNotNull(linkDao);
            org.junit.jupiter.api.Assertions.assertNotNull(otherDao);

            final M2mParent parent = new M2mParent();
            parent.id = 10L;
            parent.name = "p";
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals(0, parentDao.deleteJoinEntities(parent, List.of("others")));
                assertThrows(IllegalArgumentException.class, () -> parentDao.deleteJoinEntities(parent, List.of("unknownJoin")));
            }
        }

        @Test
        @Tag("integration")
        void customCacheZeroArgEmptyBatchWithBuiltInScopeAndSameFailureRethrow() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:custom_cache_edge_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE edge_m2m_child (id BIGINT PRIMARY KEY, label VARCHAR(64))");
            }

            final Jdbc.DaoCache customCache = mock(Jdbc.DaoCache.class);
            final CustomCacheEdgeDao dao = JdbcUtil.createDao(CustomCacheEdgeDao.class, ds, JdbcUtil.DaoCreationOptions.builder().cache(customCache).build());

            // 0-arg cached method with custom DaoCache (L6126)
            assertEquals("zero", dao.zeroArgCached());

            // Empty batch write with BOTH custom DAO cache and built-in thread-local cache (L6181, L6203-6204)
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals(List.of(), dao.batchInsert(List.of(), 10));
            }
            verify(customCache, times(1)).update(anyString(), any(), any(), any(), any());

            // Failing write where customCache.update rethrows the exact invocationFailure (L6214)
            final RuntimeException boom = new IllegalStateException("same-failure");
            doThrow(boom).when(customCache).update(anyString(), any(), any(), any(), any());
            final RuntimeException thrown = assertThrows(IllegalStateException.class, () -> dao.failingWrite(boom));
            assertSame(boom, thrown);
            assertEquals(0, thrown.getSuppressed().length);

            // Inside transaction where runCacheUpdateAfterCommit also sees failure or rethrows
            final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
            try {
                final RuntimeException thrownInTx = assertThrows(IllegalStateException.class, () -> dao.failingWrite(boom));
                assertSame(boom, thrownInTx);
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }
    }
}
