package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.AbstractList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.util.Throwables;

class JdbcUtilDaoCacheTest extends JdbcUtilTestSupport {

    @Test
    public void testScopedExecutionHelpersRejectNullCallbacks() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runWithSqlLogDisabled((Throwables.Runnable<Exception>) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callWithSqlLogDisabled((Throwables.Callable<Object, Exception>) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runIgnoringSpringTransaction((Throwables.Runnable<Exception>) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callIgnoringSpringTransaction((Throwables.Callable<Object, Exception>) null));
    }

    @Test
    public void testDaoFactoriesValidateInterfaceAndSourceBeforeOptions() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(null, null, (com.landawn.abacus.query.SqlDialect) null)).getMessage()
                .contains("daoInterface"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createDao(com.landawn.abacus.jdbc.dao.DaoBase.class, null, (com.landawn.abacus.query.SqlDialect) null)).getMessage()
                        .contains("ds"));
        verifyNoInteractions(mockDataSource);
    }

    @Test
    public void testOpenDaoCacheScope() {
        assertNull(JdbcUtil.localThreadCache_TL.get());

        final Jdbc.DaoCache scopedCache;

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            scopedCache = scope.cache();
            assertNotNull(scopedCache);
            assertSame(scopedCache, JdbcUtil.localThreadCache_TL.get());
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testOpenDaoCacheScopeWithCache() {
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache)) {
            assertSame(cache, scope.cache());
            assertSame(cache, JdbcUtil.localThreadCache_TL.get());
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testOpenDaoCacheScopeDoesNotClearCallerOwnedCache() {
        final Map<String, Object> backingMap = new java.util.concurrent.ConcurrentHashMap<>();
        backingMap.put("before", "keep");
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(backingMap);

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache)) {
            backingMap.put("during", "keep-too");
            assertSame(cache, scope.cache());
        }

        assertEquals(Map.of("before", "keep", "during", "keep-too"), backingMap);
        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testOpenDaoCacheScopeRestoresOuterCache() {
        final Jdbc.DaoCache outerCache = Jdbc.DaoCache.createByMap();
        final Jdbc.DaoCache innerCache = Jdbc.DaoCache.createByMap();

        try (JdbcUtil.DaoCacheScope outerScope = JdbcUtil.openDaoCacheScope(outerCache)) {
            assertSame(outerCache, JdbcUtil.localThreadCache_TL.get());

            try (JdbcUtil.DaoCacheScope innerScope = JdbcUtil.openDaoCacheScope(innerCache)) {
                assertSame(innerCache, JdbcUtil.localThreadCache_TL.get());
            }

            assertSame(outerCache, JdbcUtil.localThreadCache_TL.get());
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testOpenDaoCacheScopeRejectsNullCache() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.openDaoCacheScope(null));
    }

    @Test
    void closeDaoCacheScope_releasesThreadAndEnclosingBindings() throws IllegalAccessException {
        final Jdbc.DaoCache own = Jdbc.DaoCache.createByMap();
        try (JdbcUtil.DaoCacheScope outer = JdbcUtil.openDaoCacheScope()) {
            final JdbcUtil.DaoCacheScope inner = JdbcUtil.openDaoCacheScope(own);
            inner.close();
            assertSame(own, inner.cache());

            for (final java.lang.reflect.Field field : JdbcUtil.DaoCacheScope.class.getDeclaredFields()) {
                field.setAccessible(true);
                final Object value = field.get(inner);
                assertNotSame(outer.cache(), value);
                assertNotSame(outer, value);
                assertNotSame(Thread.currentThread(), value);
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testStartDaoCacheOnCurrentThread() {
        Jdbc.DaoCache cache = JdbcUtil.openDaoCacheOnCurrentThread();
        assertNotNull(cache);
        // The thread-local should now hold the cache
        assertNotNull(JdbcUtil.localThreadCache_TL.get(), "thread-local cache should be set after open");
        assertEquals(cache, JdbcUtil.localThreadCache_TL.get(), "thread-local cache should be the returned instance");

        JdbcUtil.closeDaoCacheOnCurrentThread();
        // After closing, the thread-local should be cleared
        assertNull(JdbcUtil.localThreadCache_TL.get(), "thread-local cache should be null after close");
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testStartDaoCacheOnCurrentThreadWithCache() {
        Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        Jdbc.DaoCache result = JdbcUtil.openDaoCacheOnCurrentThread(cache);

        assertEquals(cache, result);

        JdbcUtil.closeDaoCacheOnCurrentThread();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testLegacyDaoCacheLifecycleRejectedInsideScope() {
        final Jdbc.DaoCache legacyCache = JdbcUtil.openDaoCacheOnCurrentThread();

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertThrows(IllegalStateException.class, JdbcUtil::openDaoCacheOnCurrentThread);
            assertThrows(IllegalStateException.class, () -> JdbcUtil.openDaoCacheOnCurrentThread(Jdbc.DaoCache.createByMap()));
            assertThrows(IllegalStateException.class, JdbcUtil::closeDaoCacheOnCurrentThread);
            assertSame(scope.cache(), JdbcUtil.localThreadCache_TL.get());
        }

        assertSame(legacyCache, JdbcUtil.localThreadCache_TL.get());
        JdbcUtil.closeDaoCacheOnCurrentThread();
        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testCloseDaoCacheOnCurrentThread() {
        JdbcUtil.openDaoCacheOnCurrentThread();
        JdbcUtil.closeDaoCacheOnCurrentThread();
        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    // createCacheKey builds a non-null key embedding the method name and table.
    @Test
    public void testCreateCacheKey() {
        final Logger logger = LoggerFactory.getLogger(JdbcUtilTest.class);
        final String key = JdbcUtil.createCacheKey("user_account", "UserDao.list", "TestDao@1", new Object[] { "Alice", 1, List.of(1, 2) }, logger);
        assertNotNull(key);
        assertTrue(key.startsWith("UserDao.list#user_account#"));
    }

    // createCacheKey tolerates null args (treated as an empty argument array).
    @Test
    public void testCreateCacheKey_NullArgs() {
        final Logger logger = LoggerFactory.getLogger(JdbcUtilTest.class);
        final String key = JdbcUtil.createCacheKey("t", "Dao.m", "TestDao@1", null, logger);
        assertNotNull(key);
        assertTrue(key.startsWith("Dao.m#t#"));
    }

    // The key names the DAO proxy after the table, so DAOs sharing a cache never share entries, while the table stays
    // between the first and second '#', where the built-in caches read it to invalidate an updated table.
    @Test
    public void testCreateCacheKey_IncludesDaoIdentityAfterTable() {
        final Logger logger = LoggerFactory.getLogger(JdbcUtilTest.class);
        final Object[] args = { 1L };
        final String key = JdbcUtil.createCacheKey("user_account", "UserDao.get", "UserDao@1", args, logger);
        final String otherDaoKey = JdbcUtil.createCacheKey("user_account", "UserDao.get", "UserDao@2", args, logger);

        assertTrue(key.startsWith("UserDao.get#user_account#UserDao@1#"), key);
        assertNotEquals(key, otherDaoKey);
        assertEquals("user_account", com.landawn.abacus.util.Strings.substringBetween(otherDaoKey, JdbcUtil.CACHE_KEY_SEPARATOR));

        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        assertTrue(cache.put(key, "a", null, args, null));
        assertTrue(cache.put(otherDaoKey, "b", null, args, null));
        assertEquals("a", cache.get(key, null, args, null));
        assertEquals("b", cache.get(otherDaoKey, null, args, null));

        // A write through either DAO invalidates the table's entries of every DAO sharing the cache.
        final com.landawn.abacus.util.Tuple.Tuple3<java.lang.reflect.Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> sig = com.landawn.abacus.util.Tuple
                .of(Object.class.getMethods()[0], com.landawn.abacus.util.ImmutableList.empty(), int.class);
        cache.update(JdbcUtil.createCacheKey("user_account", "UserDao.update", "UserDao@2", args, logger), 1, null, args, sig);
        assertNull(cache.get(key, null, args, null));
        assertNull(cache.get(otherDaoKey, null, args, null));
    }

    @Test
    public void testLegacyCacheOpeningChecksScopeBeforeCacheArgument() {
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertThrows(IllegalStateException.class, () -> JdbcUtil.openDaoCacheOnCurrentThread(null));
            assertSame(scope.cache(), JdbcUtil.localThreadCache_TL.get());
        }
    }

    @Test
    public void testDaoCacheScopesRejectOutOfOrderClose() {
        final JdbcUtil.DaoCacheScope outerScope = JdbcUtil.openDaoCacheScope();
        final JdbcUtil.DaoCacheScope innerScope = JdbcUtil.openDaoCacheScope();

        try {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, outerScope::close);
            assertTrue(thrown.getMessage().contains("reverse order"));
            assertSame(innerScope.cache(), JdbcUtil.localThreadCache_TL.get());
        } finally {
            innerScope.close();
            outerScope.close();
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testDaoCacheScopesRejectOutOfOrderCloseWithSameCache() {
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        final JdbcUtil.DaoCacheScope outerScope = JdbcUtil.openDaoCacheScope(cache);
        final JdbcUtil.DaoCacheScope innerScope = JdbcUtil.openDaoCacheScope(cache);

        try {
            assertThrows(IllegalStateException.class, outerScope::close);
            assertSame(cache, JdbcUtil.localThreadCache_TL.get());
        } finally {
            innerScope.close();
            outerScope.close();
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testDaoCacheScopeRejectsCloseFromDifferentThread() throws InterruptedException {
        final JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope();
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        final Thread otherThread = new Thread(() -> {
            try {
                scope.close();
            } catch (final Throwable e) {
                failure.set(e);
            }
        });

        try {
            otherThread.start();
            otherThread.join();

            assertTrue(failure.get() instanceof IllegalStateException);
            assertSame(scope.cache(), JdbcUtil.localThreadCache_TL.get());
        } finally {
            scope.close();
        }

        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testDaoCacheScopeCloseIsIdempotent() {
        final JdbcUtil.DaoCacheScope outerScope = JdbcUtil.openDaoCacheScope();
        final Jdbc.DaoCache previousCache = outerScope.cache();
        final JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope();

        scope.close();
        assertSame(previousCache, JdbcUtil.localThreadCache_TL.get());

        scope.close();
        assertSame(previousCache, JdbcUtil.localThreadCache_TL.get());

        outerScope.close();
        assertNull(JdbcUtil.localThreadCache_TL.get());
    }

    @Test
    public void testManualDaoCacheLifecycleMethodsAreDeprecated() throws NoSuchMethodException {
        assertTrue(JdbcUtil.class.getMethod("openDaoCacheOnCurrentThread").isAnnotationPresent(Deprecated.class));
        assertTrue(JdbcUtil.class.getMethod("openDaoCacheOnCurrentThread", Jdbc.DaoCache.class).isAnnotationPresent(Deprecated.class));
        assertTrue(JdbcUtil.class.getMethod("closeDaoCacheOnCurrentThread").isAnnotationPresent(Deprecated.class));
        assertFalse(JdbcUtil.class.getMethod("openDaoCacheScope").isAnnotationPresent(Deprecated.class));
    }

    @Test
    public void testCreateCacheKey_NullArgsEqualsEmptyArgs() {
        final com.landawn.abacus.logging.Logger daoLogger = com.landawn.abacus.logging.LoggerFactory.getLogger(JdbcUtilDaoCacheTest.class);
        final String keyWithNullArgs = JdbcUtil.createCacheKey("user_account", "UserDao.list", "TestDao@1", null, daoLogger);
        final String keyWithEmptyArgs = JdbcUtil.createCacheKey("user_account", "UserDao.list", "TestDao@1", new Object[0], daoLogger);

        assertNotNull(keyWithNullArgs);
        assertEquals(keyWithEmptyArgs, keyWithNullArgs);
        assertTrue(keyWithNullArgs.startsWith("UserDao.list" + JdbcUtil.CACHE_KEY_SEPARATOR + "user_account" + JdbcUtil.CACHE_KEY_SEPARATOR));
    }

    @Test
    public void testCreateCacheKey_DistinctArgsDistinctKeys() {
        final com.landawn.abacus.logging.Logger daoLogger = com.landawn.abacus.logging.LoggerFactory.getLogger(JdbcUtilDaoCacheTest.class);
        final String keyA = JdbcUtil.createCacheKey("user_account", "UserDao.find", "TestDao@1", new Object[] { "Alice", 1 }, daoLogger);
        final String keyB = JdbcUtil.createCacheKey("user_account", "UserDao.find", "TestDao@1", new Object[] { "Bob", 1 }, daoLogger);
        final String keyC = JdbcUtil.createCacheKey("user_account", "UserDao.find", "TestDao@1", new Object[] { "Alice", 2 }, daoLogger);
        final String keyD = JdbcUtil.createCacheKey("user_account", "UserDao.find", "TestDao@1", new Object[] { "Alice", 1, java.util.List.of(1, 2) },
                daoLogger);

        assertNotNull(keyA);
        assertNotNull(keyB);
        assertNotNull(keyC);
        assertNotNull(keyD);
        org.junit.jupiter.api.Assertions.assertNotEquals(keyA, keyB);
        org.junit.jupiter.api.Assertions.assertNotEquals(keyA, keyC);
        org.junit.jupiter.api.Assertions.assertNotEquals(keyA, keyD);
    }

    @Test
    public void testCreateCacheKey_Repeatable() {
        final com.landawn.abacus.logging.Logger daoLogger = com.landawn.abacus.logging.LoggerFactory.getLogger(JdbcUtilDaoCacheTest.class);
        final Object[] args = { "Alice", 1, java.util.List.of(1, 2) };
        final String first = JdbcUtil.createCacheKey("user_account", "UserDao.list", "TestDao@1", args, daoLogger);
        final String second = JdbcUtil.createCacheKey("user_account", "UserDao.list", "TestDao@1", args, daoLogger);

        assertNotNull(first);
        assertEquals(first, second);
    }

    @Test
    void createCacheKey_catchesLinkageErrorAndUndeclaredCheckedThrowableButPropagatesAssertionError() {
        final Logger log = LoggerFactory.getLogger(JdbcUtilDaoCacheTest.class);

        // Disable Kryo availability so JdbcUtil.createCacheKey exercises the JSON key-collection and serialization catch blocks.
        try (MockedStatic<ParserFactory> pf = mockStatic(ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(ParserFactory::isKryoParserAvailable).thenReturn(false);

            final List<Object> linkageArg = new AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    throw new NoSuchMethodError("optional-method-missing");
                }
            };
            assertNull(JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { linkageArg }, log));

            final List<Object> interruptedArg = new AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    return sneakyThrow(new InterruptedException("cache-key-interrupted"));
                }
            };
            assertNull(JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { interruptedArg }, log));
            assertTrue(Thread.interrupted(), "interrupt flag must be restored when createCacheKey catches sneaky InterruptedException");

            final AssertionError assertionError = new AssertionError("cache-key-assertion");
            final List<Object> errorArg = new AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    throw assertionError;
                }
            };
            assertSame(assertionError,
                    assertThrows(AssertionError.class, () -> JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { errorArg }, log)));
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable, R> R sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }
}
