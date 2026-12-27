package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * Transaction review, finding 12: the DAO result cache was not transaction-aware. A result read in a transaction was stored
 * in the cache, which other threads share, although it could hold uncommitted work (also after a rollback had discarded it);
 * a cached result was served in a transaction although it missed the transaction's own writes; and a write in a transaction
 * invalidated the cache only right away, before the commit, so another thread could cache the old rows again, which then
 * outlived the commit. The cache is kept out of transactions on the DAO's data source now (a {@code JdbcUtil} transaction, or
 * a Spring-managed one that owns its connection), and such a write invalidates the cache again once the transaction has
 * committed.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DaoCacheTransactionTest extends TestBase {

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;
    private CachedItemDao dao;

    @BeforeAll
    void createDatabase() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_cache_transaction_" + UUID.randomUUID());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE cache_tx_item (id BIGINT PRIMARY KEY, name VARCHAR(20))");
        }
    }

    /** The unresolved transactions listed before the test: the registry is process-wide (see newUnresolvedTransactions). */
    private java.util.Set<Long> unresolvedBefore;

    @BeforeEach
    void resetRowsAndCache() throws SQLException {
        unresolvedBefore = SpringTransactionTracker.unresolvedTransactions()
                .stream()
                .map(SpringTransactionTracker.UnresolvedTransaction::id)
                .collect(java.util.stream.Collectors.toSet());
        try (Statement statement = keeper.createStatement()) {
            statement.executeUpdate("DELETE FROM cache_tx_item");
            statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (1, 'a')");
        }

        dao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
    }

    @AfterAll
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aResultReadInATransaction_isNotCached(final boolean spring) throws SQLException {
        inTransaction(spring, false, () -> {
            dao.addItem(2);
            assertEquals(2, dao.cachedCount(), "the transaction's own write");
        });

        assertEquals(1, dao.cachedCount(), "the result read in the rolled-back transaction was not cached");
    }

    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aWriteInATransaction_invalidatesTheCacheAgainOnceItHasCommitted(final boolean spring) throws SQLException {
        // From a cold cache (round 17 review: primed, the read below was served the result cached before the write, which a write
        // joining a JdbcUtil transaction no longer invalidates right away, so the store meanwhile was not exercised).
        inTransaction(spring, true, () -> {
            dao.addItem(2);

            // Work outside the transaction (as on another thread) reads the committed rows, and caches the result meanwhile in a
            // JdbcUtil transaction (in a Spring one, the transaction's connection holder keeps the caches out: see the external
            // review tests below).
            assertEquals(1, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()));

            assertEquals(2, dao.cachedCount(), "the transaction's own write, not the cached result");
        });

        assertEquals(2, dao.cachedCount(), "the cache was invalidated again once the transaction had committed");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshCache_overlappingReadPolicy_alwaysExecutesTheRefresh(final boolean scoped) throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        Mockito.when(custom.get(anyString(), any(), any(), any())).thenReturn(99);
        final CachedItemDao cached = scoped ? dao
                : JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(custom).build());

        try (JdbcUtil.DaoCacheScope scope = scoped ? JdbcUtil.openDaoCacheScope(custom) : null) {
            assertEquals(1, cached.countAndRefresh());
            verify(custom).update(anyString(), ArgumentMatchers.eq(1), ArgumentMatchers.same(cached), any(), any());
        }
    }

    // Round 14 review: the cache of an openDaoCacheScope was not kept out of transactions: a result read in a transaction was
    // stored there, and served after the transaction had rolled back.
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aResultReadInATransaction_isNotCachedByADaoCacheScope(final boolean spring) throws SQLException {
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, dao.countItems()); // cached in the scope

            inTransaction(spring, false, () -> {
                dao.addItem(2);
                assertEquals(2, dao.countItems(), "the transaction's own write");
            });

            assertEquals(1, dao.countItems(), "the result read in the rolled-back transaction was not cached");
        }
    }

    @Test
    void refreshCache_customDefaultWrite_invalidatesScopeEvenWithoutStandardWritePrefix() throws SQLException {
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, dao.countItems());
            dao.addItemThroughJdbcUtil(2);
            assertEquals(2, dao.countItems());
        }
    }

    // A write in a transaction invalidates the scope's cache again once the transaction has committed: the cache of a scope
    // may be shared by several threads (openDaoCacheScope(cache)).
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aWriteInATransaction_invalidatesADaoCacheScopeAgainOnceItHasCommitted(final boolean spring) throws SQLException {
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            inTransaction(spring, true, () -> {
                dao.addItem(2);

                // Work outside the transaction (as on another thread sharing the cache) reads the committed rows and caches them.
                assertEquals(1, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.countItems()));
            });

            assertEquals(2, dao.countItems(), "the cache was invalidated again once the transaction had committed");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "autocommit", "local", "spring" })
    void nestedCacheWrite_invalidatesEnclosingScopesAfterCommit(final String mode) throws SQLException {
        try (JdbcUtil.DaoCacheScope outer = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, dao.countItems());
            try (JdbcUtil.DaoCacheScope middle = JdbcUtil.openDaoCacheScope()) {
                assertEquals(1, dao.countItems());
                final Throwables.Runnable<SQLException> write = () -> {
                    try (JdbcUtil.DaoCacheScope inner = JdbcUtil.openDaoCacheScope()) {
                        dao.addItem(2);
                    }
                };

                if ("autocommit".equals(mode)) {
                    write.run();
                } else {
                    // The innermost scope has already closed when the transaction commits.
                    inTransaction("spring".equals(mode), true, write);
                }
                assertEquals(2, dao.countItems());
            }
            assertEquals(2, dao.countItems());
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void nestedCacheWrite_failingInnerUpdate_stillInvalidatesLegacyCache() throws SQLException {
        final Jdbc.DaoCache failing = Mockito.mock(Jdbc.DaoCache.class);
        final IllegalStateException failure = new IllegalStateException("cache down");
        Mockito.doThrow(failure).when(failing).update(anyString(), any(), any(), any(), any());

        JdbcUtil.openDaoCacheOnCurrentThread();
        try {
            assertEquals(1, dao.countItems());
            try (JdbcUtil.DaoCacheScope inner = JdbcUtil.openDaoCacheScope(failing)) {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.addItem(2)));
            }
            assertEquals(2, dao.countItems(), "the insert committed before the cache update failed");
        } finally {
            JdbcUtil.closeDaoCacheOnCurrentThread();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cacheStoresCannotChangeArgumentsSeenByAfterHandlers(final boolean scoped) throws SQLException {
        final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
        final ObservedDao observed = JdbcUtil.createDao(ObservedDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        // Simulate a cache replacing one argument slot while computing a private key.
        if (scoped) {
            Mockito.doAnswer(invocation -> {
                ((Object[]) invocation.getArgument(3))[0] = -1L;
                return true;
            }).when(cache).put(anyString(), any(), any(), any(), any());
        } else {
            Mockito.doAnswer(invocation -> {
                ((Object[]) invocation.getArgument(5))[0] = -1L;
                return true;
            }).when(cache).put(anyString(), any(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), any(), any(), any());
        }

        try (var scope = scoped ? JdbcUtil.openDaoCacheScope(cache) : null) {
            assertEquals(1L, observed.getId(1));
        }
        if (scoped) {
            verify(cache).put(anyString(), any(), any(), any(), any());
        } else {
            verify(cache).put(anyString(), any(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), any(), any(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void customInvalidationKeepsTheWriteArgumentsEvenAcrossAfterHandlers(final boolean spring) throws SQLException {
        final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
        final List<Object> seen = new ArrayList<>();
        Mockito.doAnswer(invocation -> {
            final Object[] args = invocation.getArgument(3);
            seen.add(args[0]);
            args[0] = -1L;
            return null;
        }).when(cache).update(anyString(), any(), any(), any(), any());

        final ObservedDao observed = JdbcUtil.createDao(ObservedDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        inTransaction(spring, true, () -> observed.addItem(2));
        assertEquals(spring ? List.of(2L, 2L) : List.of(2L), seen);
    }

    @Test
    void nestedCacheWrite_repeatedCustomCache_receivesFullKeyAndArgumentsOnce() throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        try (JdbcUtil.DaoCacheScope outer = JdbcUtil.openDaoCacheScope(custom);
             JdbcUtil.DaoCacheScope middle = JdbcUtil.openDaoCacheScope(custom);
             JdbcUtil.DaoCacheScope inner = JdbcUtil.openDaoCacheScope()) {
            dao.addItem(2);
        }

        verify(custom).update(ArgumentMatchers.argThat(key -> key.contains("#cache_tx_item#") && !key.endsWith("#")), isNull(), ArgumentMatchers.same(dao),
                ArgumentMatchers.eq(new Object[] { 2L }), notNull());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void write_sameDaoAndThreadCache_updatesItOnlyOnce(final boolean nested) throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final CachedItemDao cached = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(custom).build());
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(custom);
             JdbcUtil.DaoCacheScope inner = nested ? JdbcUtil.openDaoCacheScope() : null) {
            cached.addItem(2);
        }
        verify(custom).update(anyString(), any(), any(), notNull(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    void writeWithoutADaoCache_invalidatesTheRestoredThreadCache(final boolean nested) throws SQLException {
        final NoUpdateCountItemDao plain = JdbcUtil.createDao(NoUpdateCountItemDao.class, dataSource);
        JdbcUtil.openDaoCacheOnCurrentThread();
        try {
            assertEquals(1, plain.countItems());
            try (JdbcUtil.DaoCacheScope inner = nested ? JdbcUtil.openDaoCacheScope() : null) {
                plain.insert(item(2));
            }
            assertEquals(2, plain.countItems());
        } finally {
            JdbcUtil.closeDaoCacheOnCurrentThread();
        }
    }

    @Test
    void batchInsert_onlyBuiltInCaches_skipsArgumentSerialization() throws SQLException {
        final BatchingItemDao batching = JdbcUtil.createDao(BatchingItemDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, batching.cachedCount());
            try (var util = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                assertEquals(2, batching.batchInsert(List.of(item(2), item(3))).size());
                util.verify(() -> JdbcUtil.createCacheKey(anyString(), anyString(), anyString(), any(), any()), Mockito.never());
            }
            assertEquals(3, batching.cachedCount());
        }
    }

    // Round 14 review: every write in a transaction registered its own update of the cache to run after the commit, holding the
    // write's arguments (a batch's entities) until then: a chunked import in one transaction kept every chunk in memory, and
    // the commit scanned the cache once per chunk. A built-in cache, which invalidates by table, is updated once after the
    // commit now, without the arguments; another cache still once per write, with them. Round 16 review: a write that joins
    // the transaction (a @Query method here) no longer updates the caches right away as well: until the commit it changes
    // nothing other threads can read, and reads in the transaction bypass the caches. Round 17 review: in a JdbcUtil
    // transaction of its own only, whose commit is observed exactly; in a Spring transaction, right away too (see
    // aWriteJoiningAnEnclosingSpringTransactionFromAnotherManagersTransactionThatRollsBack_invalidatesTheCache).
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void writesInATransaction_updateABuiltInCacheOnceAfterTheCommit(final boolean spring) throws Exception {
        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.create(100, 60_000));
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);

        try {
            for (final Jdbc.DaoCache cache : List.of(builtIn, custom)) {
                final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

                inTransaction(spring, true, () -> {
                    cachedDao.addItem(cache == builtIn ? 2 : 4);
                    cachedDao.addItem(cache == builtIn ? 3 : 5);
                });
            }

            verify(builtIn, times(spring ? 2 : 0)).update(anyString(), any(), any(), notNull(), any()); // right away: in Spring only
            verify(builtIn, times(1)).update(anyString(), isNull(), any(), isNull(), any()); // once after the commit
            // After the commit, once per write (and right away too, in Spring).
            verify(custom, times(spring ? 4 : 2)).update(anyString(), any(), any(), notNull(), any());
        } finally {
            ((AutoCloseable) builtIn).close();
        }
    }

    // External review (P2): a read that fetched the rows before a write, and stored its result after the write's invalidation,
    // kept the old rows cached until they expired (the race of a cache filled on read). A read stores its result only if no
    // invalidation of its table ran since it began, and undoes a store that an invalidation overtook.
    @Test
    void aResultFetchedBeforeAWriteAndStoredAfterItsInvalidation_isNotKept() throws Exception {
        final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
        final java.util.concurrent.CountDownLatch storing = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean pauseNextStore = new java.util.concurrent.atomic.AtomicBoolean(true);

        final Jdbc.DaoCache pausing = new Jdbc.DaoCache() {
            @Override
            public Object get(final String key, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return delegate.get(key, daoProxy, args, methodSignature);
            }

            @Override
            public boolean put(final String key, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return delegate.put(key, result, daoProxy, args, methodSignature);
            }

            @Override
            public boolean put(final String key, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                if (pauseNextStore.getAndSet(false)) {
                    // The read has fetched its rows: the write runs and invalidates now, before the result is stored.
                    storing.countDown();

                    try {
                        written.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                return delegate.put(key, result, liveTime, maxIdleTime, daoProxy, args, methodSignature);
            }

            @Override
            public void update(final String key, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                delegate.update(key, result, daoProxy, args, methodSignature);
            }
        };

        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(pausing).build());
        final java.util.concurrent.CompletableFuture<Integer> reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return cachedDao.cachedCount();
            } catch (final SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        assertTrue(storing.await(10, java.util.concurrent.TimeUnit.SECONDS), "the read has fetched its rows");
        cachedDao.addItem(2); // commits (auto-commit) and invalidates the table
        written.countDown();

        assertEquals(1, reader.get(10, java.util.concurrent.TimeUnit.SECONDS), "fetched before the write");
        assertEquals(2, cachedDao.cachedCount(), "the result read before the write was not kept");
    }

    // Round 16 review: the invalidation generations were keyed by the exact table name, while the built-in caches match the
    // table of their entries ignoring case: a write through a DAO naming the table in another letter case left the generation
    // of a read through the first DAO unchanged, and the read kept the rows it had fetched before the write cached.
    @Test
    void aWriteThroughADaoNamingTheTableInAnotherCase_keepsAReadOverlappingItFromStoringOldRows() throws Exception {
        final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
        final java.util.concurrent.CountDownLatch storing = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        final Jdbc.DaoCache pausing = pausingCache(delegate, storing, written);

        final CachedItemDao reading = JdbcUtil.createDao(CachedItemDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(pausing).targetTableName("cache_tx_item").build());
        final CachedItemDao writing = JdbcUtil.createDao(CachedItemDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(pausing).targetTableName("CACHE_TX_ITEM").build());
        final java.util.concurrent.CompletableFuture<Integer> reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return reading.cachedCount();
            } catch (final SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        assertTrue(storing.await(10, java.util.concurrent.TimeUnit.SECONDS), "the read has fetched its rows");
        writing.addItem(2); // commits (auto-commit) and invalidates the table, named in upper case
        written.countDown();

        assertEquals(1, reader.get(10, java.util.concurrent.TimeUnit.SECONDS), "fetched before the write");
        assertEquals(2, reading.cachedCount(), "the result read before the write was not kept");
    }

    // Round 16 review (tests): a built-in cache removes no single entry, so a result stored by a read that an invalidation
    // overtook between its last check and its store is removed by invalidating the table.
    @Test
    void aResultStoredAfterAnInvalidationOvertookItsRead_isRemovedFromABuiltInCache() throws Exception {
        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.create(100, 60_000));
        final java.util.concurrent.CountDownLatch storing = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean pauseNextStore = new java.util.concurrent.atomic.AtomicBoolean(true);

        Mockito.doAnswer(invocation -> {
            if (pauseNextStore.getAndSet(false)) {
                storing.countDown();
                written.await(10, java.util.concurrent.TimeUnit.SECONDS);
            }

            return invocation.callRealMethod();
        }).when(builtIn).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());

        try {
            final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(builtIn).build());
            final java.util.concurrent.CompletableFuture<Integer> reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return cachedDao.cachedCount();
                } catch (final SQLException e) {
                    throw new IllegalStateException(e);
                }
            });

            assertTrue(storing.await(10, java.util.concurrent.TimeUnit.SECONDS), "the read has fetched its rows");
            cachedDao.addItem(2);
            written.countDown();

            assertEquals(1, reader.get(10, java.util.concurrent.TimeUnit.SECONDS), "fetched before the write");
            assertEquals(2, cachedDao.cachedCount(), "the stored result was removed again");
            // The invalidation removing the result stored after the write's (by table, without arguments; the write's own has
            // the write's arguments).
            verify(builtIn, times(1)).update(anyString(), isNull(), any(), isNull(), any());
        } finally {
            ((AutoCloseable) builtIn).close();
        }
    }

    // Round 16 review: a write in a transaction that joins it updates the cache once the transaction has committed only. One
    // whose own propagation commits it on its own (REQUIRES_NEW) still invalidates right away: its rows are committed, and the
    // update after the commit of the enclosing transaction, which here rolls back, never runs.
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aWriteCommittingOnItsOwnInsideATransaction_invalidatesTheCacheRightAway(final boolean spring) throws SQLException {
        assertEquals(1, dao.cachedCount()); // cached

        inTransaction(spring, false, () -> dao.addItemOnItsOwn(2));

        assertEquals(2, dao.cachedCount(), "committed on its own: the cache was invalidated right away");
    }

    // Round 16 review: a DAO interface may override dataSource() with a default method, whose data source its statements then
    // run on, while the result cache was kept out of transactions on the DAO's own data source: a result read in a transaction
    // on the overriding one was cached, and served after the transaction rolled back.
    @Test
    void aDaoOverridingItsDataSource_keepsItsCacheOutOfTransactionsOnThatDataSource() throws SQLException {
        final JdbcDataSource own = new JdbcDataSource();
        own.setURL("jdbc:h2:mem:dao_cache_own_" + UUID.randomUUID());
        OverridingDataSourceDao.TARGET.set(dataSource);

        try {
            final OverridingDataSourceDao overriding = JdbcUtil.createDao(OverridingDataSourceDao.class, own,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            inTransaction(false, false, () -> {
                JdbcUtil.executeUpdate(dataSource, "INSERT INTO cache_tx_item (id, name) VALUES (2, 'b')");
                assertEquals(2, overriding.cachedCount(), "the transaction's own write");
            });

            assertEquals(1, overriding.cachedCount(), "the result read in the rolled-back transaction was not cached");
        } finally {
            OverridingDataSourceDao.TARGET.set(null);
        }
    }

    // Round 17 review: a write joining a Spring transaction (a built-in or @Query method) left the invalidation of the caches to
    // the commit, which Spring reports for the innermost transaction on the thread only: a write to the data source of an
    // enclosing transaction from inside another transaction manager's transaction lost it when that inner one rolled back,
    // while the enclosing one committed the row, and a cache by map served the old count for good. In a Spring transaction it
    // invalidates right away as well (as before round 16).
    @Test
    void aWriteJoiningAnEnclosingSpringTransactionFromAnotherManagersTransactionThatRollsBack_invalidatesTheCache() throws SQLException {
        final JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:dao_cache_other_" + UUID.randomUUID());
        assertEquals(1, dao.cachedCount()); // cached

        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(outer -> {
            new TransactionTemplate(new DataSourceTransactionManager(other)).executeWithoutResult(inner -> {
                try {
                    dao.addItem(2); // joins the enclosing transaction, which owns the connection of the DAO's data source
                } catch (final SQLException e) {
                    throw new IllegalArgumentException(e);
                }

                inner.setRollbackOnly();
            });
        });

        assertEquals(2, countRows(), "the enclosing transaction committed the row");
        assertEquals(2, dao.cachedCount(), "the cache was invalidated");
    }

    // External review: the invalidation of a write in a Spring-managed transaction followed Spring's synchronization of the
    // innermost transaction on the thread, so for a write joining an enclosing transaction from inside another transaction
    // manager's transaction it was lost (that inner one rolled back) or ran too early (it committed first): a read outside the
    // transaction between the write and the enclosing commit stored the rows as they were before, which the cache by map kept
    // for good. While the transaction that wrote the table runs, its connection holder keeps the shared caches out of reads of
    // the table, whatever the synchronization.
    @ParameterizedTest(name = "innerRollsBack={0}, tracked={1}")
    @org.junit.jupiter.params.provider.CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    void aReadBetweenAWriteFromAnotherManagersTransactionAndTheEnclosingCommit_storesNothing(final boolean innerRollsBack, final boolean tracked)
            throws SQLException {
        final JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:dao_cache_other_" + UUID.randomUUID());
        assertEquals(1, dao.cachedCount()); // cached

        template(tracked).executeWithoutResult(outer -> {
            new TransactionTemplate(new DataSourceTransactionManager(other)).executeWithoutResult(inner -> {
                try {
                    dao.addItem(2); // joins the enclosing transaction, which owns the connection of the DAO's data source
                } catch (final SQLException e) {
                    throw new IllegalArgumentException(e);
                }

                if (innerRollsBack) {
                    inner.setRollbackOnly();
                }
            });

            // A read outside the transaction (as on another thread) sees the rows committed before it.
            try {
                assertEquals(1, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()));
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }
        });

        assertEquals(2, countRows(), "the enclosing transaction committed the row");
        assertEquals(2, dao.cachedCount(), "the read in between stored nothing");
    }

    // External review (tests): several transactions with writes of a table pending (an enclosing one, and a REQUIRES_NEW one
    // inside it that commits first): the caches stay out of the table until the last of them has completed.
    @ParameterizedTest(name = "tracked={0}")
    @ValueSource(booleans = { false, true })
    void severalPendingWriters_keepTheCachesOutUntilTheLastHasCompleted(final boolean tracked) throws SQLException {
        assertEquals(1, dao.cachedCount()); // cached

        final TransactionTemplate outer = template(tracked);
        final TransactionTemplate requiresNew = template(tracked);
        requiresNew.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        outer.executeWithoutResult(outerStatus -> {
            try {
                dao.addItem(2);

                requiresNew.executeWithoutResult(innerStatus -> {
                    try {
                        dao.addItem(3);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }
                });

                // The REQUIRES_NEW row is committed, the enclosing one is not: still kept out of the caches.
                assertEquals(2, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()));
                assertEquals(2, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()), "not stored meanwhile");
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }
        });

        assertEquals(3, dao.cachedCount(), "the last writer has committed");
    }

    // External review (tests): a read already in flight when a write in a Spring transaction registers its pending commit (it
    // began before, and its check of the pending commits saw none) still doesn't store its rows: the write's invalidation
    // changes the generation of the table the read took before it began.
    @Test
    void aReadInFlightWhenASpringTransactionWritesTheTable_storesNothing() throws Exception {
        final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
        final java.util.concurrent.CountDownLatch storing = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(pausingCache(delegate, storing, written)).build());
        final java.util.concurrent.CompletableFuture<Integer> reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return cachedDao.cachedCount();
            } catch (final SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        assertTrue(storing.await(10, java.util.concurrent.TimeUnit.SECONDS), "the read has fetched its rows");

        template(false).executeWithoutResult(status -> {
            try {
                cachedDao.addItem(2);
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }

            written.countDown();
            assertEquals(1, reader.join(), "fetched before the write");
        });

        assertEquals(2, cachedDao.cachedCount(), "the read in flight stored nothing");
    }

    // External review (tests): a tracked Spring transaction whose afterCommit callback fails still reports its completion to the
    // tracker, so the caches serve and store results of its table again once it has committed.
    @Test
    void aTrackedTransactionWithAFailingCompletionCallback_releasesTheCaches() throws Exception {
        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.createByMap());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(builtIn).build());

        final IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> template(true).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }

                    org.springframework.transaction.support.TransactionSynchronizationManager
                            .registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    throw new IllegalStateException("afterCommit failed");
                                }
                            });
                }));

        assertEquals("afterCommit failed", failure.getMessage());
        assertEquals(2, countRows(), "committed");
        assertEquals(2, cachedDao.cachedCount());
        verify(builtIn, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
        assertEquals(2, cachedDao.cachedCount(), "served from the cache");
    }

    // External review: the tracker took a failed commit (or rollback) for a completion, so the caches served and stored rows of
    // the transaction's table again before Spring's cleanup, which, restoring auto-commit, then committed the work the failed
    // commit had left pending on the connection: a read in between stored the old count for good. Such an outcome is uncertain
    // until a clean completion or explicit settlement confirmation: holder clearing does not prove reset succeeded.
    @ParameterizedTest(name = "rollback={0}, synchronization={1}")
    @org.junit.jupiter.params.provider.CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void aReadAfterAFailedCommitOrRollback_storesNothingBeforeTheCleanup(final boolean rollback, final boolean synchronization) throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean failNext = new java.util.concurrent.atomic.AtomicBoolean();
        final javax.sql.DataSource failing = failingDataSource(rollback ? "rollback" : "commit", failNext);
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, failing,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        assertEquals(1, cachedDao.cachedCount()); // cached

        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(failing);

        if (!synchronization) {
            transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        }

        final List<Integer> readsInBetween = new java.util.ArrayList<>();
        // After the tracker (registered first below): reads once the tracker has heard of the failure, before the cleanup.
        transactionManager.addListener(new org.springframework.transaction.TransactionExecutionListener() {
            @Override
            public void afterCommit(final org.springframework.transaction.TransactionExecution transaction, final Throwable commitFailure) {
                readsInBetween.add(readOutside(cachedDao, failing));
            }

            @Override
            public void afterRollback(final org.springframework.transaction.TransactionExecution transaction, final Throwable rollbackFailure) {
                readsInBetween.add(readOutside(cachedDao, failing));
            }
        });
        SpringTransactionTracker.register(transactionManager);

        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.transaction.TransactionException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }

                    failNext.set(true);

                    if (rollback) {
                        status.setRollbackOnly();
                    }
                }));

        assertEquals(List.of(1), readsInBetween, "the read in between saw the rows committed before");
        assertEquals(2, countRows(), "Spring's cleanup committed the work the failed commit or rollback left pending");
        assertEquals(2, cachedDao.cachedCount(), "the read in between stored nothing");
        final var unresolved = newUnresolvedTransactions();
        assertEquals(1, unresolved.size());
        assertTrue(SpringTransactionTracker.confirmSettled(unresolved.get(0).id())); // actual database commit verified above
    }

    // External review (tests): a commit that fails and that the transaction manager then rolls back cleanly
    // (rollbackOnCommitFailure) has completed: nothing is left pending on the connection, so the caches serve and store rows of
    // its table again right away, before the cleanup. (A clean completion also wins over a failure reported for the same
    // transaction: see SpringTransactionOwnersTest.)
    @ParameterizedTest(name = "synchronization={0}")
    @ValueSource(booleans = { false, true })
    void aFailedCommitRolledBackCleanly_releasesTheCachesBeforeTheCleanup(final boolean synchronization) throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean failNext = new java.util.concurrent.atomic.AtomicBoolean();
        final javax.sql.DataSource failing = failingDataSource("commit", failNext);
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, failing,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        assertEquals(1, cachedDao.cachedCount()); // cached

        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(failing);
        transactionManager.setRollbackOnCommitFailure(true);

        if (!synchronization) {
            transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        }

        final List<Integer> readsInBetween = new java.util.ArrayList<>();
        // After the tracker (registered first below): reads once the tracker has heard of the rollback, before the cleanup.
        transactionManager.addListener(new org.springframework.transaction.TransactionExecutionListener() {
            @Override
            public void afterRollback(final org.springframework.transaction.TransactionExecution transaction, final Throwable rollbackFailure) {
                readsInBetween.add(readOutside(cachedDao, failing));
            }
        });
        SpringTransactionTracker.register(transactionManager);

        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.transaction.TransactionException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }

                    failNext.set(true);
                }));

        assertEquals(List.of(1), readsInBetween, "the read in between saw the rows committed before");
        assertEquals(1, countRows(), "the transaction manager rolled the work back");

        // A row the caches don't hear of: a stored result keeps serving the count read in between.
        try (Statement statement = keeper.createStatement()) {
            statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (3, 'c')");
        }

        assertEquals(1, cachedDao.cachedCount(), "the read in between was stored");
    }

    // Spring logs a failed auto-commit reset and still clears a pre-bound holder, without returning its connection to a
    // pool. Pending work can commit later; holder clearing must not restore caching even for a JDBC transaction manager.
    @ParameterizedTest(name = "rollback={0}, synchronization={1}")
    @org.junit.jupiter.params.provider.CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void aFailedCompletionAndFailedResetOnAPreboundConnection_requireExplicitSettlement(final boolean rollback, final boolean synchronization)
            throws Exception {
        final Jdbc.DaoCache cache = Mockito.spy(Jdbc.DaoCache.createByMap());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        assertEquals(1, cachedDao.cachedCount());
        final var armed = new java.util.concurrent.atomic.AtomicBoolean();
        try (Connection target = dataSource.getConnection()) {
            final Connection wrapper = (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                        if (armed.get() && (method.getName().equals(rollback ? "rollback" : "commit")
                                || method.getName().equals("setAutoCommit") && Boolean.TRUE.equals(args[0]))) {
                            throw new SQLException("simulated completion/reset failure");
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (final java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            final var holder = new org.springframework.jdbc.datasource.ConnectionHolder(wrapper);
            org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(dataSource, holder);
            try {
                final DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
                if (!synchronization) {
                    manager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
                }
                SpringTransactionTracker.register(manager);
                org.junit.jupiter.api.Assertions.assertThrows(org.springframework.transaction.TransactionException.class,
                        () -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                            try {
                                cachedDao.addItem(2);
                            } catch (final SQLException e) {
                                throw new IllegalArgumentException(e);
                            }
                            armed.set(true);
                            if (rollback) {
                                status.setRollbackOnly();
                            }
                        }));
                assertTrue(JdbcUtil.hasSpringTransactionCompleted(holder), "Spring cleared the holder despite the reset failure");
                assertEquals(1, countRows());
                assertEquals(1, readOutside(cachedDao, dataSource));
                verify(cache, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
                final var unresolved = newUnresolvedTransactions();
                assertEquals(1, unresolved.size());
                target.commit(); // the pending row commits AFTER holder clearing and the uncached read
                assertEquals(2, countRows());
                assertEquals(2, readOutside(cachedDao, dataSource));
                verify(cache, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
                assertTrue(SpringTransactionTracker.confirmSettled(unresolved.get(0).id()));
                assertEquals(2, readOutside(cachedDao, dataSource));
                assertEquals(2, readOutside(cachedDao, dataSource));
                verify(cache, times(2)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
            } finally {
                org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(dataSource);
            }
        }
    }

    // A single failed commit is enough when a pre-bound connection already has auto-commit disabled: Spring neither
    // restores auto-commit nor releases that connection. Clearing its holder leaves work that can still commit later.
    @ParameterizedTest(name = "synchronization={0}")
    @ValueSource(booleans = { false, true })
    void aFailedCommitOnAPreboundConnectionWithAutoCommitDisabled_requiresExplicitSettlement(final boolean synchronization) throws Exception {
        final Jdbc.DaoCache cache = Mockito.spy(Jdbc.DaoCache.createByMap());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        assertEquals(1, cachedDao.cachedCount());
        final var commitCalls = new java.util.concurrent.atomic.AtomicInteger();
        final var autoCommitSetterCalls = new java.util.concurrent.atomic.AtomicInteger();

        try (Connection target = dataSource.getConnection()) {
            target.setAutoCommit(false); // already disabled before Spring begins the transaction
            final Connection wrapper = (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                        if (method.getName().equals("commit")) {
                            commitCalls.incrementAndGet();
                            throw new SQLException("simulated commit failure");
                        }
                        if (method.getName().equals("setAutoCommit")) {
                            autoCommitSetterCalls.incrementAndGet();
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (final java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            final var holder = new org.springframework.jdbc.datasource.ConnectionHolder(wrapper);
            org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(dataSource, holder);
            try {
                final DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
                if (!synchronization) {
                    manager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
                }
                SpringTransactionTracker.register(manager);
                org.junit.jupiter.api.Assertions.assertThrows(org.springframework.transaction.TransactionException.class,
                        () -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                            try {
                                cachedDao.addItem(2);
                            } catch (final SQLException e) {
                                throw new IllegalArgumentException(e);
                            }
                        }));

                assertEquals(1, commitCalls.get(), "only the commit failed");
                assertEquals(0, autoCommitSetterCalls.get(), "Spring never attempts to restore auto-commit");
                assertTrue(JdbcUtil.hasSpringTransactionCompleted(holder), "Spring cleared the holder despite the pending work");
                assertSame(holder, org.springframework.transaction.support.TransactionSynchronizationManager.getResource(dataSource));
                assertEquals(1, countRows());
                assertEquals(1, readOutside(cachedDao, dataSource));
                verify(cache, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
                final var unresolved = newUnresolvedTransactions();
                assertEquals(1, unresolved.size());

                target.commit(); // settle the database work after cleanup and the uncached read
                assertEquals(2, countRows());
                assertEquals(2, readOutside(cachedDao, dataSource), "the earlier read must not have cached the old count");
                verify(cache, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
                assertTrue(SpringTransactionTracker.confirmSettled(unresolved.get(0).id()));
                assertEquals(2, readOutside(cachedDao, dataSource));
                assertEquals(2, readOutside(cachedDao, dataSource));
                verify(cache, times(2)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                        any());
            } finally {
                org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(dataSource);
            }
        }
    }

    /**
     * Wraps the test's data source: the next call of a connection's no-argument {@code failingMethod} ({@code commit} or
     * {@code rollback}) after {@code failNext} is set fails, without reaching the database.
     */
    private javax.sql.DataSource failingDataSource(final String failingMethod, final java.util.concurrent.atomic.AtomicBoolean failNext) {
        return failingDataSource(failingMethod, failNext, () -> new SQLException("Simulated " + failingMethod + " failure"));
    }

    /**
     * Wraps the test's data source: the next call of a connection's no-argument {@code failingMethod} after {@code failNext}
     * is set throws the exception {@code failure} supplies, without reaching the database.
     */
    private javax.sql.DataSource failingDataSource(final String failingMethod, final java.util.concurrent.atomic.AtomicBoolean failNext,
            final java.util.function.Supplier<SQLException> failure) {
        return new org.springframework.jdbc.datasource.DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                final Connection target = super.getConnection();

                return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                        (proxy, method, args) -> {
                            if (method.getName().equals(failingMethod) && (args == null || args.length == 0) && failNext.getAndSet(false)) {
                                throw failure.get();
                            }

                            try {
                                return method.invoke(target, args);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }

    /**
     * Wraps the test's data source: every {@code executeBatch} of a prepared statement runs, then reports
     * {@code Statement.SUCCESS_NO_INFO} for each statement, as Oracle's drivers before 12c do for a prepared batch.
     */
    private javax.sql.DataSource noUpdateCountDataSource() {
        return new org.springframework.jdbc.datasource.DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                final Connection target = super.getConnection();

                return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                        (proxy, method, args) -> {
                            final Object result = invokeOn(target, method, args);

                            if (result instanceof final java.sql.PreparedStatement statement && method.getName().equals("prepareStatement")) {
                                return java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                        new Class<?>[] { java.sql.PreparedStatement.class }, (stmtProxy, stmtMethod, stmtArgs) -> {
                                            final Object stmtResult = invokeOn(statement, stmtMethod, stmtArgs);

                                            if (stmtMethod.getName().equals("executeBatch")) {
                                                java.util.Arrays.fill((int[]) stmtResult, Statement.SUCCESS_NO_INFO);
                                            }

                                            return stmtResult;
                                        });
                            }

                            return result;
                        });
            }
        };
    }

    private static Object invokeOn(final Object target, final java.lang.reflect.Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** The unresolved transactions listed now that weren't before the test: the registry is process-wide. */
    private List<SpringTransactionTracker.UnresolvedTransaction> newUnresolvedTransactions() {
        return SpringTransactionTracker.unresolvedTransactions().stream().filter(record -> !unresolvedBefore.contains(record.id())).toList();
    }

    // External review (docs): a DataSourceTransactionManager with its default settings reports every failed commit as an
    // unknown outcome, which keeps the caches out until its settlement is confirmed (see the tests above). JdbcTransactionManager
    // translates a recognized commit failure (here a serialization failure) into a DataAccessException, for which Spring rolls
    // the transaction back: the clean rollback report releases the caches without a confirmation.
    @ParameterizedTest(name = "synchronization={0}")
    @ValueSource(booleans = { false, true })
    void aTranslatedCommitFailureOfAJdbcTransactionManager_isRolledBackAndReleasesTheCaches(final boolean synchronization) throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean failNext = new java.util.concurrent.atomic.AtomicBoolean();
        final javax.sql.DataSource failing = failingDataSource("commit", failNext,
                () -> new java.sql.SQLTransactionRollbackException("Simulated serialization failure", "40001"));
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, failing,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        assertEquals(1, cachedDao.cachedCount()); // cached

        final org.springframework.jdbc.support.JdbcTransactionManager transactionManager = new org.springframework.jdbc.support.JdbcTransactionManager(failing);

        if (!synchronization) {
            transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        }

        SpringTransactionTracker.register(transactionManager);

        final RuntimeException failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }

                    failNext.set(true);
                }));

        assertTrue(failure instanceof org.springframework.dao.DataAccessException, String.valueOf(failure));
        assertEquals(1, countRows(), "Spring rolled the work back");
        assertEquals(List.of(), newUnresolvedTransactions(), "the clean rollback report settled it: no confirmation needed");

        assertEquals(1, cachedDao.cachedCount()); // read, and stored

        // A row the caches don't hear of: a stored result keeps serving the count read after the rollback.
        try (Statement statement = keeper.createStatement()) {
            statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (3, 'c')");
        }

        assertEquals(1, cachedDao.cachedCount(), "the caches serve and store the table's rows again");
    }

    private static int readOutside(final CachedItemDao cachedDao, final javax.sql.DataSource dataSource) {
        try {
            return JdbcUtil.callOutsideTransaction(dataSource, () -> cachedDao.cachedCount());
        } catch (final SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // External review: only a write joining the transaction (a built-in or @Query method) kept the caches out of its table while
    // a Spring transaction ran, while a default method of the application's may write through the transaction as well (here
    // through JdbcUtil.executeUpdate(dataSource(), ...)): a read outside the transaction before the commit stored the old
    // rows for good. Every write in a Spring transaction does now, unless its propagation leaves the transaction.
    @ParameterizedTest(name = "tracked={0}")
    @ValueSource(booleans = { false, true })
    void aDefaultMethodWritingThroughASpringTransaction_keepsTheCachesOutUntilItCompletes(final boolean tracked) throws SQLException {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);

        if (tracked) {
            transactionManager.addListener(new SpringTransactionTracker());
        }

        assertEquals(1, dao.cachedCount()); // cached

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            try {
                dao.addItemThroughJdbcUtil(2);
                assertEquals(1, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()));
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }
        });

        assertEquals(2, countRows());
        assertEquals(2, dao.cachedCount(), "the read in between stored nothing");
    }

    // External review: an execution listener registered before the tracker that threw from afterCommit kept Spring from
    // calling the tracker's, so the transaction stayed pending, and the caches kept out of its table, for good. The tracker's
    // synchronization reports completion too; without it the missing report remains blocked until explicitly confirmed.
    @ParameterizedTest(name = "synchronization={0}")
    @ValueSource(booleans = { false, true })
    void aListenerFailingBeforeTheTracker_stillReleasesTheCaches(final boolean synchronization) throws Exception {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);

        if (!synchronization) {
            transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        }

        transactionManager.addListener(new org.springframework.transaction.TransactionExecutionListener() {
            @Override
            public void afterCommit(final org.springframework.transaction.TransactionExecution transaction, final Throwable commitFailure) {
                throw new IllegalStateException("listener failed");
            }
        });
        transactionManager.addListener(new SpringTransactionTracker());

        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.createByMap());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(builtIn).build());

        final IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }
                }));

        assertEquals("listener failed", failure.getMessage());
        assertEquals(2, countRows(), "committed");
        assertEquals(2, cachedDao.cachedCount());
        assertEquals(2, cachedDao.cachedCount());
        if (!synchronization) {
            verify(builtIn, times(0)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(),
                    any());
            final var unresolved = newUnresolvedTransactions();
            assertEquals(1, unresolved.size());
            assertTrue(SpringTransactionTracker.confirmSettled(unresolved.get(0).id())); // database commit verified above
            assertEquals(2, cachedDao.cachedCount());
        }
        verify(builtIn, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
    }

    // External review: registering the tracker first does not keep every report. Spring calls the afterCommit (afterRollback)
    // listeners only once every listener's beforeCommit (beforeRollback) has returned, so a listener after the tracker that
    // throws a TransactionException other than an UnexpectedRollbackException (here a TransactionSystemException) from
    // beforeCommit, or anything from beforeRollback, keeps Spring from calling the tracker's too; with synchronization
    // disabled no report comes at all. (An UnexpectedRollbackException is reported as a clean rollback, which is
    // unsupported: see the tracker.) Spring's cleanup then commits the work the skipped commit or
    // rollback left on the connection (restoring auto-commit), so the caches stay out of the table until its settlement is
    // confirmed. Detected here on the transaction's own thread (another thread's detection is best-effort: see the tracker).
    @ParameterizedTest(name = "rollback={0}")
    @ValueSource(booleans = { false, true })
    void aListenerFailingAfterTheTrackerBeforeTheCompletion_leavesTheCachesBlockedUntilConfirmed(final boolean rollback) throws Exception {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        transactionManager.addListener(new org.springframework.transaction.TransactionExecutionListener() {
            @Override
            public void beforeCommit(final org.springframework.transaction.TransactionExecution transaction) {
                throw new org.springframework.transaction.TransactionSystemException("beforeCommit listener failed");
            }

            @Override
            public void beforeRollback(final org.springframework.transaction.TransactionExecution transaction) {
                throw new IllegalStateException("beforeRollback listener failed");
            }
        });
        SpringTransactionTracker.register(transactionManager);
        assertTrue(transactionManager.getTransactionExecutionListeners().iterator().next() instanceof SpringTransactionTracker, "tracker first");

        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.createByMap());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(builtIn).build());

        final RuntimeException failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        cachedDao.addItem(2);
                    } catch (final SQLException e) {
                        throw new IllegalArgumentException(e);
                    }

                    if (rollback) {
                        status.setRollbackOnly();
                    }
                }));

        assertEquals(rollback ? "beforeRollback listener failed" : "beforeCommit listener failed", failure.getMessage());
        assertEquals(2, countRows(), "Spring's cleanup committed the work the skipped " + (rollback ? "rollback" : "commit") + " left pending");

        final var unresolved = newUnresolvedTransactions();
        assertEquals(1, unresolved.size());
        assertEquals("no completion report", unresolved.get(0).failure());
        assertEquals(2, cachedDao.cachedCount());
        assertEquals(2, cachedDao.cachedCount());
        verify(builtIn, times(0)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());

        assertTrue(SpringTransactionTracker.confirmSettled(unresolved.get(0).id())); // database commit verified above
        assertEquals(2, cachedDao.cachedCount());
        verify(builtIn, times(1)).put(anyString(), any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
    }

    // External review: with Spring's transaction synchronization disabled, a write in a Spring transaction ran both of its
    // invalidations right away, before the commit: a read outside the transaction in between stored the old rows for good.
    @Test
    void aReadBetweenAWriteAndTheCommitOfASpringTransactionWithoutSynchronization_storesNothing() throws SQLException {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        final TransactionTemplate unsynchronized = new TransactionTemplate(transactionManager);

        // The DAO's cache.
        assertEquals(1, dao.cachedCount()); // cached

        unsynchronized.executeWithoutResult(status -> {
            try {
                dao.addItem(2);
                assertEquals(1, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.cachedCount()));
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }
        });

        assertEquals(2, dao.cachedCount(), "the read in between stored nothing in the DAO's cache");

        // The cache of an openDaoCacheScope, which the scope's thread fills.
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(2, dao.countItems()); // cached in the scope

            unsynchronized.executeWithoutResult(status -> {
                try {
                    dao.addItem(3);
                    assertEquals(2, (int) JdbcUtil.callOutsideTransaction(dataSource, () -> dao.countItems()));
                } catch (final SQLException e) {
                    throw new IllegalArgumentException(e);
                }
            });

            assertEquals(3, dao.countItems(), "nor in the scope's");
        }
    }

    // Round 17 review: the built-in default overloads (batchInsert(Collection) here, which delegates to the abstract
    // batchInsert(Collection, int)) were taken for the application's code, which may commit on its own, so a write through them
    // in a JdbcUtil transaction updated the cache right away as well, once per call.
    @Test
    void aWriteThroughABuiltInDefaultOverloadInAJdbcUtilTransaction_updatesTheCacheAfterTheCommitOnly() throws Exception {
        final Jdbc.DaoCache builtIn = Mockito.spy(Jdbc.DaoCache.create(100, 60_000));

        try {
            final BatchingItemDao batching = JdbcUtil.createDao(BatchingItemDao.class, dataSource,
                    JdbcUtil.DaoCreationOptions.builder().cache(builtIn).build());
            assertEquals(1, batching.cachedCount()); // cached

            inTransaction(false, true, () -> assertEquals(2, batching.batchInsert(List.of(item(2), item(3))).size()));

            verify(builtIn, times(0)).update(anyString(), any(), any(), notNull(), any()); // not right away
            verify(builtIn, times(1)).update(anyString(), isNull(), any(), isNull(), any()); // once after the commit
            assertEquals(3, batching.cachedCount());
        } finally {
            ((AutoCloseable) builtIn).close();
        }
    }

    // Review 2026-11-02: a built-in batch write returns the sum of the positive update counts, so with a driver that reports
    // Statement.SUCCESS_NO_INFO for its statements (Oracle before 12c, for every statement of a prepared batch) it returns 0
    // although it changed rows. The built-in caches took that 0 for "no row changed" and skipped the invalidation, so the
    // cache of an openDaoCacheScope (a cache by map by default) kept serving the old result of a CRUD DAO's reads.
    @Test
    void aBuiltInBatchWriteWhoseDriverReportsNoUpdateCounts_invalidatesTheBuiltInScopeCaches() throws Exception {
        final NoUpdateCountItemDao itemDao = JdbcUtil.createDao(NoUpdateCountItemDao.class, noUpdateCountDataSource());
        final Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(100, 0);

        try {
            for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                try (Statement statement = keeper.createStatement()) {
                    statement.executeUpdate("DELETE FROM cache_tx_item");
                    statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
                }

                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache)) {
                    assertEquals(3, itemDao.countItems()); // cached in the scope

                    assertEquals(0, itemDao.batchDelete(List.of(item(1), item(2))), "every update count is SUCCESS_NO_INFO");
                    assertEquals(1, countRows(), "the rows were deleted");
                    assertEquals(1, itemDao.countItems(), "the scope's cache was invalidated: " + cache.getClass().getSimpleName());

                    assertEquals(0, itemDao.batchDeleteByIds(List.of(3L)), "a single-element batch too");
                    assertEquals(0, countRows());
                    assertEquals(0, itemDao.countItems(), "the scope's cache was invalidated: " + cache.getClass().getSimpleName());
                }
            }
        } finally {
            defaultCache.close();
        }
    }

    // batchUpdate reports the same 0 for a driver's SUCCESS_NO_INFO counts, and must invalidate as batchDelete does.
    @Test
    void aBuiltInBatchUpdateWhoseDriverReportsNoUpdateCounts_invalidatesTheBuiltInScopeCaches() throws Exception {
        final NoUpdateCountItemDao itemDao = JdbcUtil.createDao(NoUpdateCountItemDao.class, noUpdateCountDataSource());
        final Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(100, 0);

        try {
            for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                try (Statement statement = keeper.createStatement()) {
                    statement.executeUpdate("DELETE FROM cache_tx_item");
                    statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
                }

                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache)) {
                    assertEquals(0, itemDao.countRenamedItems()); // cached in the scope

                    assertEquals(0, itemDao.batchUpdate(List.of(item(1), item(2))), "every update count is SUCCESS_NO_INFO");
                    assertEquals(2, itemDao.countRenamedItems(), "the scope's cache was invalidated: " + cache.getClass().getSimpleName());

                    assertEquals(0, itemDao.batchUpdate(List.of(item(3))), "a single-element batch too");
                    assertEquals(3, itemDao.countRenamedItems(), "the scope's cache was invalidated: " + cache.getClass().getSimpleName());
                }
            }
        } finally {
            defaultCache.close();
        }
    }

    // A built-in batch write of an empty (or null) collection runs no SQL (it returns 0 at once): it no longer invalidates the
    // cache, which made a loop of empty batches scan and clear the table's entries every time.
    @Test
    void aBuiltInBatchWriteOfNoElement_leavesTheBuiltInScopeCachesAlone() throws Exception {
        final NoUpdateCountItemDao itemDao = JdbcUtil.createDao(NoUpdateCountItemDao.class, dataSource);
        final Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(100, 0);

        try {
            for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                try (Statement statement = keeper.createStatement()) {
                    statement.executeUpdate("DELETE FROM cache_tx_item");
                    statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (1, 'a')");
                }

                try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache)) {
                    assertEquals(1, itemDao.countItems()); // cached in the scope

                    try (Statement statement = keeper.createStatement()) {
                        statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (2, 'b')"); // not seen by the cache
                    }

                    assertEquals(0, itemDao.batchDelete(List.of()));
                    assertEquals(0, itemDao.batchDeleteByIds(List.of()));
                    assertEquals(0, itemDao.batchUpdate(List.of()));
                    assertEquals(0, itemDao.batchUpdate(List.of(), 10));
                    assertEquals(0, itemDao.batchDelete(null));
                    assertEquals(1, itemDao.countItems(), "an empty batch did not invalidate: " + cache.getClass().getSimpleName());

                    // A non-empty batch that changed no row still invalidates (its 0 may hide SUCCESS_NO_INFO counts).
                    assertEquals(0, itemDao.batchDeleteByIds(List.of(99L)));
                    assertEquals(2, itemDao.countItems(), "a non-empty batch invalidated: " + cache.getClass().getSimpleName());
                }
            }
        } finally {
            defaultCache.close();
        }
    }

    @Test
    void batchDeleteByIds_doesNotExecuteRowsAddedAfterCapturingAnEmptyBatch() throws SQLException {
        final NoUpdateCountItemDao itemDao = JdbcUtil.createDao(NoUpdateCountItemDao.class, dataSource);
        // Simulate a live view gaining a row immediately after reporting that the batch is empty.
        final List<Long> ids = new ArrayList<>() {
            @Override
            public boolean isEmpty() {
                final boolean empty = super.isEmpty();
                if (empty) {
                    add(1L);
                }
                return empty;
            }
        };

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, itemDao.countItems());
            final int deleted = itemDao.batchDeleteByIds(ids, 1);
            assertEquals(countRows(), itemDao.countItems(), "The cache must not retain a row deleted by a second read of the IDs");
            assertEquals(0, deleted);
            assertEquals(List.of(1L), ids);
        }
    }

    @Test
    void batchSave_preservesCachedReadsWhenTheSnapshotLosesItsLastRow() throws SQLException {
        final NoUpdateCountItemDao itemDao = JdbcUtil.createDao(NoUpdateCountItemDao.class, dataSource);
        final List<CachedItem> items = new ArrayList<>(List.of(item(2))) {
            @Override
            public Object[] toArray() {
                clear();
                return super.toArray();
            }
        };

        try (var scope = JdbcUtil.openDaoCacheScope();
             Statement statement = keeper.createStatement()) {
            assertEquals(1, itemDao.countItems());
            // This external insert becomes visible to countItems only if the empty batch evicts the cached count.
            statement.executeUpdate("INSERT INTO cache_tx_item (id, name) VALUES (3, 'other')");
            itemDao.batchSave(items, 1);
            assertEquals(2, countRows());
            assertEquals(1, itemDao.countItems());
        }
    }

    // Round 17 review (tests): a write whose propagation leaves the transaction (NOT_SUPPORTED) commits on its own, so it
    // invalidates the cache right away, also when the transaction then rolls back.
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aWriteLeavingTheTransactionInsideIt_invalidatesTheCacheRightAway(final boolean spring) throws SQLException {
        assertEquals(1, dao.cachedCount()); // cached

        inTransaction(spring, false, () -> dao.addItemOutsideTransaction(2));

        assertEquals(2, countRows(), "committed on its own");
        assertEquals(2, dao.cachedCount(), "the cache was invalidated right away");
    }

    // Round 17 review (tests): with Spring's transaction synchronization disabled, the commit of a Spring transaction can't be
    // observed: a write in it invalidates the cache right away only.
    @Test
    void aWriteInASpringTransactionWithoutSynchronization_invalidatesTheCacheRightAway() throws SQLException {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transactionManager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        assertEquals(1, dao.cachedCount()); // cached

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            try {
                dao.addItem(2);
                assertEquals(2, dao.cachedCount(), "the transaction's own write, not the cached result");
            } catch (final SQLException e) {
                throw new IllegalArgumentException(e);
            }
        });

        assertEquals(2, dao.cachedCount());
    }

    // Round 17 review: a default override of dataSource() did not inherit @NonDBOperation, so it was processed as a database
    // operation: a type-level cache annotation whose filter matched it wrapped it, and the cache wrapper, which calls
    // dataSource() for its transaction checks, recursed until a StackOverflowError (as did every cached method calling it).
    @Test
    void aDefaultOverrideOfDataSource_isNoDatabaseOperation() throws SQLException {
        final JdbcDataSource own = new JdbcDataSource();
        own.setURL("jdbc:h2:mem:dao_cache_own_" + UUID.randomUUID());
        OverridingDataSourceDao.TARGET.set(dataSource);

        try {
            final FilteredOverridingDataSourceDao filtered = JdbcUtil.createDao(FilteredOverridingDataSourceDao.class, own,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            assertSame(dataSource, filtered.dataSource());
            assertEquals(1, filtered.cachedCount());
            JdbcUtil.executeUpdate(dataSource, "INSERT INTO cache_tx_item (id, name) VALUES (2, 'b')");
            assertEquals(1, filtered.cachedCount(), "served from the cache");

            inTransaction(false, false, () -> assertEquals(2, filtered.cachedCount(), "in a transaction on the overriding data source"));
        } finally {
            OverridingDataSourceDao.TARGET.set(null);
        }
    }

    // Round 17 review: the invalidation generations hashed a table name by UTF-16 char, while equalsIgnoreCase compares a
    // supplementary character (a surrogate pair) as a code point: two names it takes for equal had different generations.
    @Test
    void tableNamesEqualIgnoringCase_shareAGeneration() throws Exception {
        final Class<?> generations = Class.forName(DaoImpl.class.getName() + "$CacheGenerations");
        final java.lang.reflect.Method slotOf = generations.getDeclaredMethod("slotOf", String.class);
        slotOf.setAccessible(true);

        // Deseret capital and small long I.
        final String upper = "t_\uD801\uDC00";
        final String lower = "t_\uD801\uDC28";
        assertTrue(upper.equalsIgnoreCase(lower));
        assertEquals(slotOf.invoke(null, upper), slotOf.invoke(null, lower));
        assertEquals(slotOf.invoke(null, "users"), slotOf.invoke(null, "USERS"));
    }

    // Round 17 review: the failure of a custom cache's update() for a write joining a JdbcUtil transaction, which updates the
    // cache once the transaction has committed only, is logged there, not thrown from the write; in a Spring transaction, the
    // update right away throws it from the write.
    @ParameterizedTest(name = "spring={0}")
    @ValueSource(booleans = { false, true })
    void aCustomCacheUpdateFailure_isThrownFromTheWriteOnlyWhenItUpdatesRightAway(final boolean spring) throws Exception {
        final Jdbc.DaoCache failing = Mockito.mock(Jdbc.DaoCache.class);
        Mockito.doThrow(new IllegalStateException("cache down")).when(failing).update(anyString(), any(), any(), any(), any());
        final CachedItemDao cachedDao = JdbcUtil.createDao(CachedItemDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(failing).build());

        if (spring) {
            final IllegalStateException thrown = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> inTransaction(true, true, () -> cachedDao.addItem(2)));
            assertEquals("cache down", thrown.getMessage());
            assertEquals(1, countRows(), "the failure rolled the Spring transaction back");
        } else {
            inTransaction(false, true, () -> cachedDao.addItem(2));
            assertEquals(2, countRows(), "committed; the update after the commit failed and was logged");
        }

        verify(failing, Mockito.atLeastOnce()).update(anyString(), any(), any(), notNull(), any());
    }

    private TransactionTemplate template(final boolean tracked) {
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);

        if (tracked) {
            transactionManager.addListener(new SpringTransactionTracker());
        }

        return new TransactionTemplate(transactionManager);
    }

    private int countRows() throws SQLException {
        try (Statement statement = keeper.createStatement();
             java.sql.ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM cache_tx_item")) {
            assertTrue(resultSet.next());
            return resultSet.getInt(1);
        }
    }

    private static CachedItem item(final long id) {
        final CachedItem item = new CachedItem();
        item.setId(id);
        item.setName("x" + id);
        return item;
    }

    private static Jdbc.DaoCache pausingCache(final Jdbc.DaoCache delegate, final java.util.concurrent.CountDownLatch storing,
            final java.util.concurrent.CountDownLatch written) {
        final java.util.concurrent.atomic.AtomicBoolean pauseNextStore = new java.util.concurrent.atomic.AtomicBoolean(true);

        return new Jdbc.DaoCache() {
            @Override
            public Object get(final String key, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return delegate.get(key, daoProxy, args, methodSignature);
            }

            @Override
            public boolean put(final String key, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return delegate.put(key, result, daoProxy, args, methodSignature);
            }

            @Override
            public boolean put(final String key, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                if (pauseNextStore.getAndSet(false)) {
                    storing.countDown();

                    try {
                        written.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                return delegate.put(key, result, liveTime, maxIdleTime, daoProxy, args, methodSignature);
            }

            @Override
            public void update(final String key, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<java.lang.reflect.Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                delegate.update(key, result, daoProxy, args, methodSignature);
            }
        };
    }

    private void inTransaction(final boolean spring, final boolean commit, final Throwables.Runnable<SQLException> work) throws SQLException {
        if (spring) {
            new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
                try {
                    work.run();
                } catch (final SQLException e) {
                    throw new IllegalArgumentException(e);
                }

                if (!commit) {
                    status.setRollbackOnly();
                }
            });
        } else {
            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

            try {
                work.run();

                if (commit) {
                    tran.commit();
                }
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }
    }

    @Table("cache_tx_item")
    public static class CachedItem {
        @Id
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface ObservedDao extends NonUpdateCrudDao<CachedItem, Long, ObservedDao> {
        Jdbc.Handler<ObservedDao> OBSERVE = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (signature._1.getName().equals("getId")) {
                assertEquals(result, args[0]);
            } else {
                assertEquals(2L, args[0]);
                args[0] = 99L; // A deferred update must have captured its own argument slots by now.
            }
        });

        @Handler(qualifier = "OBSERVE")
        @CacheResult(enabled = true)
        @Query("SELECT id FROM cache_tx_item WHERE id = :id")
        long getId(@Bind("id") long id) throws SQLException;

        @Handler(qualifier = "OBSERVE")
        @RefreshCache
        @Query("INSERT INTO cache_tx_item (id, name) VALUES (:id, 'x')")
        void addItem(@Bind("id") long id) throws SQLException;
    }

    public interface CachedItemDao extends NonUpdateCrudDao<CachedItem, Long, CachedItemDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int cachedCount() throws SQLException;

        @RefreshCache
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int countAndRefresh() throws SQLException;

        @RefreshCache
        @Query("INSERT INTO cache_tx_item (id, name) VALUES (:id, 'x')")
        void addItem(@Bind("id") long id) throws SQLException;

        // Not cached by the DAO's cache: by the cache of an openDaoCacheScope only.
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int countItems() throws SQLException;

        @RefreshCache
        @com.landawn.abacus.jdbc.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("INSERT INTO cache_tx_item (id, name) VALUES (:id, 'x')")
        void addItemOnItsOwn(@Bind("id") long id) throws SQLException;

        @RefreshCache
        @com.landawn.abacus.jdbc.annotation.Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("INSERT INTO cache_tx_item (id, name) VALUES (:id, 'x')")
        void addItemOutsideTransaction(@Bind("id") long id) throws SQLException;

        @RefreshCache
        default void addItemThroughJdbcUtil(final long id) throws SQLException {
            JdbcUtil.executeUpdate(dataSource(), "INSERT INTO cache_tx_item (id, name) VALUES (?, 'x')", id);
        }
    }

    @RefreshCache(filter = "batchInsert")
    public interface BatchingItemDao extends NonUpdateCrudDao<CachedItem, Long, BatchingItemDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int cachedCount() throws SQLException;
    }

    // A DAO cache needs a NonUpdate/ReadOnly DAO, which has no batch update or delete: a CRUD DAO's reads are cached by the
    // cache of an openDaoCacheScope only.
    public interface NoUpdateCountItemDao extends com.landawn.abacus.jdbc.dao.CrudDao<CachedItem, Long, NoUpdateCountItemDao> {
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int countItems() throws SQLException;

        // item(id) names its row "x" + id.
        @Query("SELECT COUNT(*) FROM cache_tx_item WHERE name LIKE 'x%'")
        int countRenamedItems() throws SQLException;
    }

    @CacheResult(enabled = true, filter = { "cached", "dataSource" })
    public interface FilteredOverridingDataSourceDao extends NonUpdateCrudDao<CachedItem, Long, FilteredOverridingDataSourceDao> {
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int cachedCount() throws SQLException;

        @Override
        default javax.sql.DataSource dataSource() {
            return OverridingDataSourceDao.TARGET.get();
        }
    }

    public interface OverridingDataSourceDao extends NonUpdateCrudDao<CachedItem, Long, OverridingDataSourceDao> {
        java.util.concurrent.atomic.AtomicReference<javax.sql.DataSource> TARGET = new java.util.concurrent.atomic.AtomicReference<>();

        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int cachedCount() throws SQLException;

        @Override
        default javax.sql.DataSource dataSource() {
            return TARGET.get();
        }
    }

    // ---- Batch insert ID generation, enclosing rollback snapshot & PendingCommits ALL_TABLES ----

    @Table("cache_tx_auto_item")
    @Id("id")
    public static class AutoIdItem {
        private long storedId;
        private String name;
        private Runnable onSetId;
        private Runnable onGetId;

        public AutoIdItem() {
        }

        public AutoIdItem(final long id, final String name) {
            storedId = id;
            this.name = name;
        }

        public long getId() {
            if (onGetId != null) {
                onGetId.run();
            }
            return storedId;
        }

        public void setId(final long id) {
            if (onSetId != null) {
                final Runnable cb = onSetId;
                onSetId = null;
                cb.run();
            }
            storedId = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @com.landawn.abacus.jdbc.annotation.DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface PartialGeneratorDao extends com.landawn.abacus.jdbc.dao.CrudDao<AutoIdItem, Long, PartialGeneratorDao> {
        java.util.concurrent.atomic.AtomicInteger GEN_SEQ = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        default Long generateId() {
            final int n = GEN_SEQ.getAndIncrement();
            return n == 0 ? 500L : 0L;
        }
    }

    public interface AutoIdPlainDao extends com.landawn.abacus.jdbc.dao.CrudDao<AutoIdItem, Long, AutoIdPlainDao> {
    }

    @RefreshCache(filter = { "writeAll" })
    public interface EmptyTableNameCacheDao extends com.landawn.abacus.jdbc.dao.NonUpdateDao<CachedItem, EmptyTableNameCacheDao> {
        @Override
        default String targetTableName() {
            return "";
        }

        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM cache_tx_item")
        int cachedCount() throws SQLException;

        @Query("INSERT INTO cache_tx_item (id, name) VALUES (:id, 'empty-tbl')")
        void writeAll(@Bind("id") long id) throws SQLException;
    }

    @Test
    void batchInsertPartialGenerator_enclosingMarkedRollback_andAfterFailedWriteVmError() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS cache_tx_auto_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64))");
            st.executeUpdate("DELETE FROM cache_tx_auto_item");
        }

        // Partial generator: sets explicit ID on first row, leaves default 0 on second row (L5854)
        PartialGeneratorDao.GEN_SEQ.set(0);
        final PartialGeneratorDao genDao = JdbcUtil.createDao(PartialGeneratorDao.class, dataSource);
        final AutoIdItem first = new AutoIdItem(0L, "gen1");
        final AutoIdItem second = new AutoIdItem(0L, "gen2");
        final List<Long> ids = genDao.batchInsert(List.of(first, second));
        assertEquals(2, ids.size());
        assertEquals(500L, first.getId());
        assertTrue(second.getId() > 0);

        // mayBindId with suppliedSql referencing non-ID property (L5989)
        final AutoIdPlainDao plainDao = JdbcUtil.createDao(AutoIdPlainDao.class, dataSource);
        final AutoIdItem third = new AutoIdItem(0L, "namedOnly");
        final Long generatedId = plainDao.insert("INSERT INTO cache_tx_auto_item (name) VALUES (:name)", third);
        assertTrue(generatedId != null && generatedId > 0);

        // Enclosing non-Spring JdbcUtil transaction marked rollback during ID setter (L6055)
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource);
        final AutoIdItem markedItem = new AutoIdItem(0L, "marked");
        try {
            markedItem.onSetId = () -> {
                final SqlTransaction nested = JdbcUtil.beginTransaction(dataSource);
                nested.rollback();
            };
            plainDao.insert(markedItem);
            assertTrue(markedItem.getId() > 0);
        } finally {
            outer.rollbackIfNotCommitted();
        }
        assertEquals(0L, markedItem.getId());

        // afterFailedWrite when ID setter throws RuntimeException and ID getter throws VirtualMachineError (L6077)
        final SqlTransaction vmTx = JdbcUtil.beginTransaction(dataSource);
        try {
            final AutoIdItem vmItem = new AutoIdItem(0L, "vmErr");
            final java.util.concurrent.atomic.AtomicBoolean triggerOom = new java.util.concurrent.atomic.AtomicBoolean(false);
            vmItem.onSetId = () -> {
                triggerOom.set(true);
                throw new IllegalStateException("setter-fail");
            };
            vmItem.onGetId = () -> {
                if (triggerOom.getAndSet(false)) {
                    throw new OutOfMemoryError("getter-oom");
                }
            };
            final OutOfMemoryError oom = assertThrows(OutOfMemoryError.class, () -> plainDao.insert(vmItem));
            assertEquals("getter-oom", oom.getMessage());
            assertTrue(oom.getSuppressed().length >= 1);
            assertEquals("setter-fail", oom.getSuppressed()[0].getMessage());
        } finally {
            vmTx.rollbackIfNotCommitted();
        }
    }

    @Test
    void emptyTableNameWriteInsideSpringTransaction_usesAllTablesPendingCommitsSlot() throws SQLException {
        final EmptyTableNameCacheDao emptyTableDao = JdbcUtil.createDao(EmptyTableNameCacheDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        assertEquals(1, emptyTableDao.cachedCount());

        final DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        final TransactionTemplate template = new TransactionTemplate(txManager);
        template.executeWithoutResult(status -> {
            try {
                emptyTableDao.writeAll(901L);
                // While Spring transaction is open, PendingCommits ALL_TABLES slot is active
                assertEquals(2, emptyTableDao.cachedCount());
            } catch (final SQLException e) {
                throw new RuntimeException(e);
            }
        });
        assertEquals(2, emptyTableDao.cachedCount());
    }
}
